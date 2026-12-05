package xakariya.classlink.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Delivers ClassLink transactional emails over HTTPS via a Google Apps Script Web App backed by Gmail MailApp.
 * Never exposes the shared secret or sensitive email content in logs or persisted error messages.
 */
@Service
public class GoogleAppsScriptEmailSender {

    private static final Logger log = LoggerFactory.getLogger(GoogleAppsScriptEmailSender.class);

    public static final String DEFAULT_GOOGLE_SCRIPT_URL =
            "https://script.google.com/macros/s/AKfycbwv-SsgsY4J3SBv62ioWVqxHEJ7ZJ8_gQBBx_zRGI-KtxCUJNzv9lK_XZxAnhK4HMZ_/exec";
    public static final int DEFAULT_TIMEOUT_MS = 15000;
    public static final int DEFAULT_MAX_RETRIES = 2;
    private static final int MAX_REDIRECTS = 5;

    private static final Pattern SIMPLE_EMAIL_PATTERN = Pattern.compile(
            "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$"
    );
    private static final Pattern BASIC_AUTH_PATTERN = Pattern.compile("(?i)Basic\\s+[^\\s,;\"']+");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[^\\s,;\"']+");

    /** Pluggable HTTP transport for clean unit/mock testing without network sockets when desired. */
    @FunctionalInterface
    public interface HttpTransport {
        HttpExchangeResult execute(String method, URI uri, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException;
    }

    public record HttpExchangeResult(int statusCode, String body, String locationHeader) {
        public HttpExchangeResult(int statusCode, String body) {
            this(statusCode, body, null);
        }
    }

    public enum EmailErrorType {
        MISSING_CONFIGURATION,
        INVALID_SECRET,
        INVALID_RECIPIENT,
        MISSING_EMAIL_FIELDS,
        SCRIPT_AUTHORIZATION_ERROR,
        GMAIL_QUOTA_EXCEEDED,
        NETWORK_CONNECT_TIMEOUT,
        NETWORK_TIMEOUT,
        NETWORK_ERROR,
        REDIRECT_ERROR,
        HTTP_429_RATE_LIMITED,
        HTTP_5XX_SERVER_ERROR,
        HTTP_4XX_ERROR,
        SCRIPT_EXECUTION_ERROR,
        UNEXPECTED_RESPONSE_FORMAT,
        SERIALIZATION_ERROR,
        INTERRUPTED
    }

    public record EmailSendResult(
            String requestId,
            int httpStatus,
            boolean success,
            String providerMessage,
            String recipientEmail
    ) {}

    public static class EmailDeliveryException extends RuntimeException {
        private final String requestId;
        private final int statusCode;
        private final boolean retryable;
        private final EmailErrorType errorType;

        public EmailDeliveryException(String requestId,
                                      String message,
                                      int statusCode,
                                      boolean retryable,
                                      EmailErrorType errorType) {
            this(requestId, message, statusCode, retryable, errorType, null);
        }

        public EmailDeliveryException(String requestId,
                                      String message,
                                      int statusCode,
                                      boolean retryable,
                                      EmailErrorType errorType,
                                      Throwable cause) {
            super(message, cause);
            this.requestId = requestId != null ? requestId : "";
            this.statusCode = statusCode;
            this.retryable = retryable;
            this.errorType = errorType != null ? errorType : EmailErrorType.SCRIPT_EXECUTION_ERROR;
        }

        public String getRequestId() {
            return requestId;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public boolean isRetryable() {
            return retryable;
        }

        public EmailErrorType getErrorType() {
            return errorType;
        }
    }

    private final URI scriptUri;
    private final String scriptSecret;
    private final int timeoutMs;
    private final int maxRetries;
    private final HttpTransport transport;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public GoogleAppsScriptEmailSender(
            @Value("${app.email.google-script-url:" + DEFAULT_GOOGLE_SCRIPT_URL + "}") String scriptUrl,
            @Value("${app.email.google-script-secret:}") String scriptSecret,
            @Value("${app.email.timeout:" + DEFAULT_TIMEOUT_MS + "}") int timeoutMs,
            @Value("${app.email.max-retries:" + DEFAULT_MAX_RETRIES + "}") int maxRetries) {
        this(scriptUrl, scriptSecret, timeoutMs, maxRetries, null);
        logStartupConfigurationStatus();
    }

    public GoogleAppsScriptEmailSender(String scriptUrl,
                                       String scriptSecret,
                                       int timeoutMs,
                                       int maxRetries,
                                       HttpTransport transport) {
        String normalizedUrl = normalizeConfigValue(scriptUrl);
        String resolvedUrl = !normalizedUrl.isBlank() ? normalizedUrl : DEFAULT_GOOGLE_SCRIPT_URL;
        this.scriptUri = validateAndParseUri(resolvedUrl);
        this.scriptSecret = normalizeConfigValue(scriptSecret);
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        this.maxRetries = Math.max(1, maxRetries);
        this.transport = transport != null ? transport : new LazyJavaHttpTransport(this.timeoutMs);
    }

    private void logStartupConfigurationStatus() {
        boolean configured = isConfigured();
        log.info("[EMAIL CONFIG] Google Apps Script configured: {} | url={} | timeoutMs={} | maxRetries={}",
                configured, scriptUri, timeoutMs, maxRetries);
        if (!configured) {
            log.error("[EMAIL CONFIG] Email sending is UNAVAILABLE. Missing required environment variables: {}",
                    String.join(", ", getMissingConfigurationFields()));
        }
    }

    private static String normalizeConfigValue(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return trimmed.substring(1, trimmed.length() - 1).trim();
            }
        }
        return trimmed;
    }

    private static URI validateAndParseUri(String rawUrl) {
        URI uri = URI.create(rawUrl);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        boolean isLoopback = "localhost".equals(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "[::1]".equals(host);
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback)) {
            throw new IllegalArgumentException("Google Apps Script URL must use HTTPS: " + rawUrl);
        }
        return uri;
    }

    /** Lazily instantiates java.net.http.HttpClient on first send so context startup does not open sockets early. */
    private static final class LazyJavaHttpTransport implements HttpTransport {
        private final int timeoutMs;
        private volatile HttpClient client;

        private LazyJavaHttpTransport(int timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        private HttpClient getClient() {
            HttpClient existing = this.client;
            if (existing == null) {
                synchronized (this) {
                    existing = this.client;
                    if (existing == null) {
                        existing = HttpClient.newBuilder()
                                .connectTimeout(Duration.ofMillis(timeoutMs))
                                .followRedirects(HttpClient.Redirect.NORMAL)
                                .build();
                        this.client = existing;
                    }
                }
            }
            return existing;
        }

        @Override
        public HttpExchangeResult execute(String method, URI uri, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(timeoutMs));
            if ("GET".equalsIgnoreCase(method)) {
                builder.GET();
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofString(
                        jsonBody != null ? jsonBody : "", StandardCharsets.UTF_8));
            }
            if (headers != null) {
                headers.forEach(builder::header);
            }
            HttpResponse<String> response = getClient().send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            String location = response.headers().firstValue("Location").orElse(null);
            return new HttpExchangeResult(response.statusCode(), response.body(), location);
        }
    }

    public boolean isConfigured() {
        return scriptUri != null && !scriptSecret.isEmpty();
    }

    public List<String> getMissingConfigurationFields() {
        List<String> missing = new ArrayList<>();
        if (scriptUri == null) missing.add("GOOGLE_SCRIPT_URL");
        if (scriptSecret.isEmpty()) missing.add("GOOGLE_SCRIPT_SECRET");
        return List.copyOf(missing);
    }

    public String getScriptUrl() {
        return scriptUri.toString();
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public boolean isValidRecipientEmail(String email) {
        if (email == null || email.isBlank()) {
            return false;
        }
        String trimmed = email.trim();
        return !trimmed.contains("..") && SIMPLE_EMAIL_PATTERN.matcher(trimmed).matches();
    }

    /**
     * Sends an HTML email with automatic retry for transient errors (never retries permanent errors
     * or ambiguous post-connect timeouts) and returns the traceable requestId.
     */
    public String sendHtmlEmail(String toEmail, String subject, String htmlBody) {
        return sendHtmlEmailWithRetry(toEmail, subject, htmlBody).requestId();
    }

    /**
     * Sends an HTML email with automatic retry ONLY for safely retryable errors.
     */
    public EmailSendResult sendHtmlEmailWithRetry(String toEmail, String subject, String htmlBody) {
        String requestId = UUID.randomUUID().toString();
        EmailDeliveryException lastError = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                return executeSingleAttempt(requestId, attempt, maxRetries, toEmail, subject, htmlBody);
            } catch (EmailDeliveryException e) {
                lastError = e;
                if (!e.isRetryable() || attempt == maxRetries) {
                    throw e;
                }
                log.warn("[EMAIL RETRY] Request ID: {} | attempt={}/{} | errorType={} | reason={}",
                        requestId, attempt, maxRetries, e.getErrorType(), sanitizeErrorMessage(e));
            }
        }

        throw lastError;
    }

    /**
     * Performs a single HTTP attempt (used by NotificationService when it manages persisted retry tracking).
     */
    public EmailSendResult sendHtmlEmailDetailed(String toEmail, String subject, String htmlBody) {
        String requestId = UUID.randomUUID().toString();
        return executeSingleAttempt(requestId, 1, 1, toEmail, subject, htmlBody);
    }

    private EmailSendResult executeSingleAttempt(String requestId,
                                                 int attempt,
                                                 int totalAttempts,
                                                 String toEmail,
                                                 String subject,
                                                 String htmlBody) {
        String sanitizedTo = toEmail != null ? toEmail.trim() : "";
        String sanitizedSubject = subject != null ? subject.trim() : "";
        String sanitizedHtml = htmlBody != null ? htmlBody : "";

        log.info("[EMAIL REQUEST] Request ID: {} | attempt={}/{} | configured={} | to={} | subject={}",
                requestId, attempt, totalAttempts, isConfigured(),
                sanitizedTo.isEmpty() ? "<empty>" : sanitizedTo, sanitizedSubject);

        if (!isConfigured()) {
            String msg = "Google Apps Script non configuré (GOOGLE_SCRIPT_SECRET manquant)";
            log.error("[EMAIL ERROR] Request ID: {} | errorType=MISSING_CONFIGURATION | Reason: {}", requestId, msg);
            throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.MISSING_CONFIGURATION);
        }

        if (!isValidRecipientEmail(sanitizedTo)) {
            String msg = sanitizedTo.isEmpty()
                    ? "Adresse email destinataire manquante"
                    : "Adresse email destinataire invalide : " + sanitizedTo;
            log.error("[EMAIL ERROR] Request ID: {} | errorType=INVALID_RECIPIENT | Reason: {}", requestId, msg);
            throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.INVALID_RECIPIENT);
        }

        if (sanitizedSubject.isEmpty() || sanitizedHtml.isBlank()) {
            String msg = "Champs email requis manquants (subject ou html)";
            log.error("[EMAIL ERROR] Request ID: {} | errorType=MISSING_EMAIL_FIELDS | Reason: {}", requestId, msg);
            throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.MISSING_EMAIL_FIELDS);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("secret", scriptSecret);
        payload.put("to", sanitizedTo);
        payload.put("subject", sanitizedSubject);
        payload.put("html", sanitizedHtml);

        final String jsonBody;
        try {
            jsonBody = mapper.writeValueAsString(payload);
        } catch (IOException e) {
            String msg = "Impossible de sérialiser la requête Google Apps Script";
            log.error("[EMAIL ERROR] Request ID: {} | errorType=SERIALIZATION_ERROR | Reason: {}",
                    requestId, sanitizeErrorMessage(e));
            throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.SERIALIZATION_ERROR, e);
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "ClassLink-Backend/1.0");

        HttpExchangeResult response = executeWithRedirects(requestId, headers, jsonBody);
        int status = response.statusCode();
        String body = response.body() != null ? response.body() : "";

        if (status == 401 || status == 403) {
            String msg = "Google Apps Script a refusé l'accès (HTTP " + status + ") : autorisation requise";
            log.error("[EMAIL ERROR] Request ID: {} | errorType=SCRIPT_AUTHORIZATION_ERROR | httpStatus={} | Reason: {}",
                    requestId, status, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.SCRIPT_AUTHORIZATION_ERROR);
        }
        if (status == 429) {
            String msg = "Limite de débit Google Apps Script atteinte (HTTP 429)";
            log.warn("[EMAIL ERROR] Request ID: {} | errorType=HTTP_429_RATE_LIMITED | httpStatus={} | Reason: {}",
                    requestId, status, msg);
            throw new EmailDeliveryException(requestId, msg, status, true, EmailErrorType.HTTP_429_RATE_LIMITED);
        }
        if (status >= 500) {
            String msg = "Erreur serveur Google Apps Script (HTTP " + status + ")";
            log.warn("[EMAIL ERROR] Request ID: {} | errorType=HTTP_5XX_SERVER_ERROR | httpStatus={} | Reason: {}",
                    requestId, status, msg);
            throw new EmailDeliveryException(requestId, msg, status, true, EmailErrorType.HTTP_5XX_SERVER_ERROR);
        }
        if (status < 200 || status >= 300) {
            String msg = "Erreur HTTP Google Apps Script (" + status + ") : " + sanitizeString(body);
            log.error("[EMAIL ERROR] Request ID: {} | errorType=HTTP_4XX_ERROR | httpStatus={} | Reason: {}",
                    requestId, status, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.HTTP_4XX_ERROR);
        }

        EmailSendResult result = parseAndVerifyScriptResponse(requestId, status, body, sanitizedTo);
        log.info("[EMAIL RESPONSE] Request ID: {} | Google Apps Script accepted email | httpStatus={} | message={}",
                requestId, result.httpStatus(), result.providerMessage());
        log.info("[EMAIL SUCCESS] Request ID: {} | to={}", requestId, result.recipientEmail());
        return result;
    }

    private HttpExchangeResult executeWithRedirects(String requestId,
                                                    Map<String, String> postHeaders,
                                                    String jsonBody) {
        String method = "POST";
        URI currentUri = scriptUri;
        Map<String, String> currentHeaders = new LinkedHashMap<>(postHeaders);
        String currentBody = jsonBody;

        for (int redirectCount = 0; redirectCount <= MAX_REDIRECTS; redirectCount++) {
            final HttpExchangeResult response;
            try {
                response = transport.execute(method, currentUri, currentHeaders, currentBody);
            } catch (HttpConnectTimeoutException e) {
                String msg = "Délai de connexion dépassé vers Google Apps Script : " + sanitizeErrorMessage(e);
                log.warn("[EMAIL ERROR] Request ID: {} | errorType=NETWORK_CONNECT_TIMEOUT | Reason: {}",
                        requestId, msg);
                throw new EmailDeliveryException(requestId, msg, 0, true, EmailErrorType.NETWORK_CONNECT_TIMEOUT, e);
            } catch (HttpTimeoutException e) {
                // Do not blindly retry an ambiguous post-connect timeout because MailApp may have already sent the email.
                String msg = "Délai d'attente de réponse dépassé vers Google Apps Script : " + sanitizeErrorMessage(e);
                log.error("[EMAIL ERROR] Request ID: {} | errorType=NETWORK_TIMEOUT | Reason: {}",
                        requestId, msg);
                throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.NETWORK_TIMEOUT, e);
            } catch (IOException e) {
                String msg = "Erreur réseau vers Google Apps Script : " + sanitizeErrorMessage(e);
                log.warn("[EMAIL ERROR] Request ID: {} | errorType=NETWORK_ERROR | Reason: {}",
                        requestId, msg);
                throw new EmailDeliveryException(requestId, msg, 0, true, EmailErrorType.NETWORK_ERROR, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                String msg = "Envoi email Google Apps Script interrompu";
                log.error("[EMAIL ERROR] Request ID: {} | errorType=INTERRUPTED | Reason: {}", requestId, msg);
                throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.INTERRUPTED, e);
            }

            int status = response.statusCode();
            if (!isRedirectStatus(status)) {
                return response;
            }

            String location = response.locationHeader();
            if (location == null || location.isBlank()) {
                String msg = "Redirection Google Apps Script invalide (en-tête Location manquant, HTTP " + status + ")";
                log.error("[EMAIL ERROR] Request ID: {} | errorType=REDIRECT_ERROR | Reason: {}", requestId, msg);
                throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.REDIRECT_ERROR);
            }

            URI targetUri;
            try {
                targetUri = currentUri.resolve(location.trim());
            } catch (IllegalArgumentException e) {
                String msg = "URL de redirection Google Apps Script invalide : " + sanitizeString(location);
                log.error("[EMAIL ERROR] Request ID: {} | errorType=REDIRECT_ERROR | Reason: {}", requestId, msg);
                throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.REDIRECT_ERROR, e);
            }

            String currentScheme = currentUri.getScheme() != null ? currentUri.getScheme().toLowerCase(Locale.ROOT) : "";
            String targetScheme = targetUri.getScheme() != null ? targetUri.getScheme().toLowerCase(Locale.ROOT) : "";
            if ("https".equals(currentScheme) && !"https".equals(targetScheme)) {
                String msg = "Redirection HTTPS vers HTTP refusée pour des raisons de sécurité";
                log.error("[EMAIL ERROR] Request ID: {} | errorType=REDIRECT_ERROR | Reason: {}", requestId, msg);
                throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.REDIRECT_ERROR);
            }

            String targetHost = targetUri.getHost() != null ? targetUri.getHost().toLowerCase(Locale.ROOT) : "";
            if (targetHost.contains("accounts.google.com")) {
                String msg = "Redirection vers accounts.google.com : le déploiement Google Apps Script nécessite un accès public ('Anyone')";
                log.error("[EMAIL ERROR] Request ID: {} | errorType=SCRIPT_AUTHORIZATION_ERROR | Reason: {}",
                        requestId, msg);
                throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.SCRIPT_AUTHORIZATION_ERROR);
            }

            log.info("[EMAIL REDIRECT] Request ID: {} | status={} | targetHost={}", requestId, status, targetHost);

            currentUri = targetUri;
            if (status == 301 || status == 302 || status == 303) {
                method = "GET";
                currentBody = null;
                currentHeaders = new LinkedHashMap<>();
                currentHeaders.put("Accept", "application/json");
                currentHeaders.put("User-Agent", "ClassLink-Backend/1.0");
            }
        }

        String msg = "Trop de redirections (" + MAX_REDIRECTS + ") lors de l'appel Google Apps Script";
        log.error("[EMAIL ERROR] Request ID: {} | errorType=REDIRECT_ERROR | Reason: {}", requestId, msg);
        throw new EmailDeliveryException(requestId, msg, 0, false, EmailErrorType.REDIRECT_ERROR);
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private EmailSendResult parseAndVerifyScriptResponse(String requestId,
                                                         int status,
                                                         String responseBody,
                                                         String recipientEmail) {
        if (responseBody == null || responseBody.isBlank()) {
            String msg = "Réponse Google Apps Script vide malgré HTTP " + status;
            log.error("[EMAIL ERROR] Request ID: {} | errorType=UNEXPECTED_RESPONSE_FORMAT | Reason: {}",
                    requestId, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.UNEXPECTED_RESPONSE_FORMAT);
        }

        String trimmed = responseBody.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("<") || lower.contains("<html")) {
            if (lower.contains("accounts.google.com") || lower.contains("servicelogin") || lower.contains("sign in")) {
                String msg = "Google Apps Script a renvoyé une page de connexion Google (vérifiez l'accès 'Anyone' du Web App)";
                log.error("[EMAIL ERROR] Request ID: {} | errorType=SCRIPT_AUTHORIZATION_ERROR | Reason: {}",
                        requestId, msg);
                throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.SCRIPT_AUTHORIZATION_ERROR);
            }
            String msg = "Réponse HTML inattendue de Google Apps Script au lieu de JSON";
            log.error("[EMAIL ERROR] Request ID: {} | errorType=UNEXPECTED_RESPONSE_FORMAT | Reason: {}",
                    requestId, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.UNEXPECTED_RESPONSE_FORMAT);
        }

        final JsonNode root;
        try {
            root = mapper.readTree(trimmed);
        } catch (Exception e) {
            String msg = "Réponse JSON invalide de Google Apps Script : " + sanitizeString(trimmed);
            log.error("[EMAIL ERROR] Request ID: {} | errorType=UNEXPECTED_RESPONSE_FORMAT | Reason: {}",
                    requestId, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.UNEXPECTED_RESPONSE_FORMAT, e);
        }

        if (root == null || !root.isObject() || !root.has("success") || !root.get("success").isBoolean()) {
            String msg = "Format de réponse Google Apps Script invalide (champ booléen 'success' manquant) : "
                    + sanitizeString(trimmed);
            log.error("[EMAIL ERROR] Request ID: {} | errorType=UNEXPECTED_RESPONSE_FORMAT | Reason: {}",
                    requestId, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, EmailErrorType.UNEXPECTED_RESPONSE_FORMAT);
        }

        boolean success = root.get("success").asBoolean();
        String providerMessage = root.hasNonNull("message") ? root.get("message").asText("").trim() : "";
        String sanitizedMessage = sanitizeString(providerMessage);

        if (!success) {
            EmailErrorType errorType = classifyScriptFailureMessage(providerMessage);
            String msg = "Rejet Google Apps Script (" + errorType + ") : "
                    + (sanitizedMessage.isEmpty() ? "Erreur inconnue" : sanitizedMessage);
            log.error("[EMAIL ERROR] Request ID: {} | errorType={} | Reason: {}", requestId, errorType, msg);
            throw new EmailDeliveryException(requestId, msg, status, false, errorType);
        }

        return new EmailSendResult(
                requestId,
                status,
                true,
                sanitizedMessage.isEmpty() ? "Email sent" : sanitizedMessage,
                recipientEmail
        );
    }

    private static EmailErrorType classifyScriptFailureMessage(String message) {
        String lower = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (lower.contains("unauthorized") || lower.contains("invalid secret")) {
            return EmailErrorType.INVALID_SECRET;
        }
        if (lower.contains("missing email fields")) {
            return EmailErrorType.MISSING_EMAIL_FIELDS;
        }
        if (lower.contains("quota") || lower.contains("limit exceeded") || lower.contains("too many times")) {
            return EmailErrorType.GMAIL_QUOTA_EXCEEDED;
        }
        if (lower.contains("authorization") || lower.contains("permission")) {
            return EmailErrorType.SCRIPT_AUTHORIZATION_ERROR;
        }
        return EmailErrorType.SCRIPT_EXECUTION_ERROR;
    }

    public String sanitizeErrorMessage(Throwable error) {
        if (error == null) {
            return "Erreur d'envoi email inconnue";
        }
        String msg = error.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = error.getClass().getSimpleName();
        }
        return sanitizeString(msg);
    }

    private String sanitizeString(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String sanitized = raw;
        if (!scriptSecret.isEmpty()) {
            sanitized = sanitized.replace(scriptSecret, "***");
        }
        sanitized = BASIC_AUTH_PATTERN.matcher(sanitized).replaceAll("Basic ***");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer ***");
        return sanitized.length() > 300 ? sanitized.substring(0, 300) : sanitized;
    }

    @Override
    public String toString() {
        return "GoogleAppsScriptEmailSender{scriptUri=" + scriptUri
                + ", configured=" + isConfigured()
                + ", timeoutMs=" + timeoutMs
                + ", maxRetries=" + maxRetries + "}";
    }
}
