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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Delivers ClassLink transactional emails over HTTPS (port 443) via the Mailjet Send API v3.1.
 * Never exposes API keys, secret keys, or authorization headers in logs or persisted error messages.
 */
@Service
public class MailjetEmailSender {

    private static final Logger log = LoggerFactory.getLogger(MailjetEmailSender.class);

    public static final String DEFAULT_MAILJET_API_URL = "https://api.mailjet.com/v3.1/send";

    private static final Pattern SIMPLE_EMAIL_PATTERN = Pattern.compile(
            "^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$"
    );
    private static final Pattern DISPLAY_NAME_EMAIL_PATTERN = Pattern.compile(
            "^(.+?)<([A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})>$"
    );
    private static final Pattern BASIC_AUTH_PATTERN = Pattern.compile("(?i)Basic\\s+[^\\s,;\"']+");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[^\\s,;\"']+");

    /** Pluggable HTTP transport for clean unit/mock testing without network sockets when desired. */
    @FunctionalInterface
    public interface HttpTransport {
        HttpExchangeResult execute(URI uri, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException;
    }

    public record HttpExchangeResult(int statusCode, String body) {}

    public record SenderIdentity(String email, String name) {}

    public enum MailjetErrorType {
        MISSING_CONFIGURATION,
        INVALID_SENDER,
        INVALID_RECIPIENT,
        HTTP_400_BAD_REQUEST,
        HTTP_401_UNAUTHORIZED,
        HTTP_403_FORBIDDEN,
        HTTP_429_RATE_LIMITED,
        HTTP_5XX_SERVER_ERROR,
        NETWORK_TIMEOUT,
        NETWORK_ERROR,
        MESSAGE_LEVEL_ERROR,
        SERIALIZATION_ERROR,
        INTERRUPTED,
        UNKNOWN_HTTP_ERROR
    }

    public record MailjetSendResult(
            int httpStatus,
            String messageStatus,
            String messageId,
            String messageUuid,
            String recipientEmail,
            String senderEmail
    ) {}

    public static class MailjetDeliveryException extends RuntimeException {
        private final int statusCode;
        private final boolean retryable;
        private final MailjetErrorType errorType;

        public MailjetDeliveryException(String message, int statusCode, boolean retryable) {
            this(message, statusCode, retryable, inferErrorType(statusCode), null);
        }

        public MailjetDeliveryException(String message, int statusCode, boolean retryable, Throwable cause) {
            this(message, statusCode, retryable, inferErrorType(statusCode), cause);
        }

        public MailjetDeliveryException(String message,
                                        int statusCode,
                                        boolean retryable,
                                        MailjetErrorType errorType) {
            this(message, statusCode, retryable, errorType, null);
        }

        public MailjetDeliveryException(String message,
                                        int statusCode,
                                        boolean retryable,
                                        MailjetErrorType errorType,
                                        Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
            this.retryable = retryable;
            this.errorType = errorType != null ? errorType : inferErrorType(statusCode);
        }

        private static MailjetErrorType inferErrorType(int statusCode) {
            if (statusCode == 400 || statusCode == 422) return MailjetErrorType.HTTP_400_BAD_REQUEST;
            if (statusCode == 401) return MailjetErrorType.HTTP_401_UNAUTHORIZED;
            if (statusCode == 403) return MailjetErrorType.HTTP_403_FORBIDDEN;
            if (statusCode == 429) return MailjetErrorType.HTTP_429_RATE_LIMITED;
            if (statusCode >= 500) return MailjetErrorType.HTTP_5XX_SERVER_ERROR;
            if (statusCode >= 200 && statusCode < 300) return MailjetErrorType.MESSAGE_LEVEL_ERROR;
            return MailjetErrorType.UNKNOWN_HTTP_ERROR;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public boolean isRetryable() {
            return retryable;
        }

        public MailjetErrorType getErrorType() {
            return errorType;
        }
    }

    private final String apiKey;
    private final String secretKey;
    private final String basicToken;
    private final String mailFrom;
    private final URI apiUri;
    private final HttpTransport transport;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public MailjetEmailSender(@Value("${mailjet.api-key:}") String apiKey,
                              @Value("${mailjet.secret-key:}") String secretKey,
                              @Value("${app.mail.from:}") String mailFrom,
                              @Value("${mailjet.api-url:" + DEFAULT_MAILJET_API_URL + "}") String apiUrl) {
        this(apiKey, secretKey, mailFrom, apiUrl, buildDefaultHttpTransport());
        logStartupConfigurationStatus();
    }

    public MailjetEmailSender(String apiKey,
                              String secretKey,
                              String mailFrom,
                              String apiUrl,
                              HttpTransport transport) {
        this.apiKey = normalizeConfigValue(apiKey);
        this.secretKey = normalizeConfigValue(secretKey);
        this.basicToken = (!this.apiKey.isEmpty() || !this.secretKey.isEmpty())
                ? Base64.getEncoder().encodeToString((this.apiKey + ":" + this.secretKey).getBytes(StandardCharsets.UTF_8))
                : "";
        this.mailFrom = normalizeConfigValue(mailFrom);
        String normalizedUrl = normalizeConfigValue(apiUrl);
        String resolvedUrl = !normalizedUrl.isBlank() ? normalizedUrl : DEFAULT_MAILJET_API_URL;
        this.apiUri = validateAndParseUri(resolvedUrl);
        this.transport = transport != null ? transport : buildDefaultHttpTransport();
    }

    private void logStartupConfigurationStatus() {
        boolean configured = isConfigured();
        boolean senderValid = isValidSenderAddress(mailFrom);
        log.info(
                "[MAILJET CONFIG] configured={} | apiKeyConfigured={} | secretKeyConfigured={} | mailFromConfigured={} | senderValid={} | apiUrl={}",
                configured,
                !apiKey.isEmpty(),
                !secretKey.isEmpty(),
                !mailFrom.isEmpty(),
                senderValid,
                apiUri
        );
        if (!configured) {
            log.warn("[MAILJET CONFIG] Mailjet n'est pas complètement configuré. Variables manquantes : {}",
                    String.join(", ", getMissingConfigurationFields()));
        } else if (!senderValid) {
            log.warn("[MAILJET CONFIG] MAIL_FROM invalide : '{}'. Utilisez par exemple 'ClassLink <zakariyalaswad@gmail.com>'.",
                    mailFrom);
        } else if (mailFrom.toLowerCase(Locale.ROOT).contains(".onrender.com")) {
            log.warn("[MAILJET CONFIG] MAIL_FROM utilise un sous-domaine Render ('{}') qui peut être en statut Pending dans Mailjet. "
                    + "Utilisez un expéditeur vérifié Active (ex: 'ClassLink <zakariyalaswad@gmail.com>').", mailFrom);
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

    private static HttpTransport buildDefaultHttpTransport() {
        return new LazyJavaHttpTransport();
    }

    /** Lazily instantiates java.net.http.HttpClient on first send so context startup does not open sockets early. */
    private static final class LazyJavaHttpTransport implements HttpTransport {
        private volatile HttpClient client;

        private HttpClient getClient() {
            HttpClient existing = this.client;
            if (existing == null) {
                synchronized (this) {
                    existing = this.client;
                    if (existing == null) {
                        existing = HttpClient.newBuilder()
                                .connectTimeout(Duration.ofSeconds(10))
                                .build();
                        this.client = existing;
                    }
                }
            }
            return existing;
        }

        @Override
        public HttpExchangeResult execute(URI uri, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            headers.forEach(builder::header);
            HttpResponse<String> response = getClient().send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            return new HttpExchangeResult(response.statusCode(), response.body());
        }
    }

    private static URI validateAndParseUri(String rawUrl) {
        URI uri = URI.create(rawUrl);
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        boolean isLoopback = "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback)) {
            throw new IllegalArgumentException("Mailjet API URL must use HTTPS (port 443): " + rawUrl);
        }
        return uri;
    }

    public boolean isConfigured() {
        return !apiKey.isEmpty() && !secretKey.isEmpty() && !mailFrom.isEmpty();
    }

    public List<String> getMissingConfigurationFields() {
        List<String> missing = new ArrayList<>();
        if (apiKey.isEmpty()) missing.add("MAILJET_API_KEY");
        if (secretKey.isEmpty()) missing.add("MAILJET_SECRET_KEY");
        if (mailFrom.isEmpty()) missing.add("MAIL_FROM");
        return List.copyOf(missing);
    }

    public String getMailFrom() {
        return mailFrom;
    }

    public String getApiUrl() {
        return apiUri.toString();
    }

    public boolean isValidRecipientEmail(String email) {
        if (email == null || email.isBlank()) {
            return false;
        }
        String trimmed = email.trim();
        return !trimmed.contains("..") && SIMPLE_EMAIL_PATTERN.matcher(trimmed).matches();
    }

    public boolean isValidSenderAddress(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        String trimmed = normalizeConfigValue(candidate);
        if (trimmed.contains("..")) {
            return false;
        }
        if (SIMPLE_EMAIL_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        Matcher m = DISPLAY_NAME_EMAIL_PATTERN.matcher(trimmed);
        return m.matches() && !stripOuterQuotes(m.group(1)).isEmpty() && !m.group(2).contains("..");
    }

    private static String stripOuterQuotes(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return trimmed.substring(1, trimmed.length() - 1).trim();
            }
        }
        return trimmed;
    }

    public SenderIdentity resolveSenderIdentity() {
        if (mailFrom.isEmpty()) {
            throw new MailjetDeliveryException(
                    "Configuration Mailjet incomplète (MAIL_FROM manquant)",
                    0,
                    false,
                    MailjetErrorType.MISSING_CONFIGURATION
            );
        }
        if (!isValidSenderAddress(mailFrom)) {
            throw new MailjetDeliveryException(
                    "Adresse d'expéditeur MAIL_FROM invalide : " + mailFrom,
                    0,
                    false,
                    MailjetErrorType.INVALID_SENDER
            );
        }
        Matcher m = DISPLAY_NAME_EMAIL_PATTERN.matcher(mailFrom);
        if (m.matches()) {
            String name = stripOuterQuotes(m.group(1));
            String email = m.group(2).trim();
            return new SenderIdentity(email, name.isEmpty() ? "ClassLink" : name);
        }
        return new SenderIdentity(mailFrom.trim(), "ClassLink");
    }

    /**
     * Sends a single multipart (HTML + plain-text) email through the Mailjet Send API v3.1.
     *
     * @return the Mailjet MessageID / MessageUUID returned by the API
     */
    public String sendHtmlEmail(String toEmail, String subject, String htmlBody, String plainTextBody) {
        return sendHtmlEmailDetailed(toEmail, subject, htmlBody, plainTextBody).messageId();
    }

    /**
     * Sends a single multipart (HTML + plain-text) email through the Mailjet Send API v3.1
     * and returns full HTTP + message-level verification details.
     */
    public MailjetSendResult sendHtmlEmailDetailed(String toEmail,
                                                   String subject,
                                                   String htmlBody,
                                                   String plainTextBody) {
        String sanitizedTo = toEmail != null ? toEmail.trim() : "";
        String sanitizedSubject = subject != null ? subject : "";

        log.info("[MAILJET INVOKED] configured={} | to={} | subject={}",
                isConfigured(), sanitizedTo.isEmpty() ? "<vide>" : sanitizedTo, sanitizedSubject);

        if (apiKey.isEmpty()) {
            log.error("[MAILJET CONFIG ERROR] Envoi annulé vers <{}> : MAILJET_API_KEY manquante", sanitizedTo);
            throw new MailjetDeliveryException(
                    "Mailjet API non configurée (MAILJET_API_KEY manquante)",
                    0,
                    false,
                    MailjetErrorType.MISSING_CONFIGURATION
            );
        }
        if (secretKey.isEmpty()) {
            log.error("[MAILJET CONFIG ERROR] Envoi annulé vers <{}> : MAILJET_SECRET_KEY manquante", sanitizedTo);
            throw new MailjetDeliveryException(
                    "Mailjet API non configurée (MAILJET_SECRET_KEY manquante)",
                    0,
                    false,
                    MailjetErrorType.MISSING_CONFIGURATION
            );
        }

        final SenderIdentity sender;
        try {
            sender = resolveSenderIdentity();
        } catch (MailjetDeliveryException e) {
            log.error("[MAILJET SENDER ERROR] errorType={} | detail={}", e.getErrorType(), e.getMessage());
            throw e;
        }

        if (sanitizedTo.isEmpty()) {
            log.warn("[MAILJET RECIPIENT INVALID] Adresse email destinataire manquante");
            throw new MailjetDeliveryException(
                    "Adresse email destinataire manquante",
                    0,
                    false,
                    MailjetErrorType.INVALID_RECIPIENT
            );
        }
        if (!isValidRecipientEmail(sanitizedTo)) {
            log.warn("[MAILJET RECIPIENT INVALID] Adresse email destinataire invalide : <{}>", sanitizedTo);
            throw new MailjetDeliveryException(
                    "Adresse email destinataire invalide : " + sanitizedTo,
                    0,
                    false,
                    MailjetErrorType.INVALID_RECIPIENT
            );
        }

        Map<String, Object> fromObj = new LinkedHashMap<>();
        fromObj.put("Email", sender.email());
        fromObj.put("Name", sender.name());

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("From", fromObj);
        message.put("To", List.of(Map.of("Email", sanitizedTo)));
        message.put("Subject", sanitizedSubject);
        message.put("HTMLPart", htmlBody != null ? htmlBody : "");
        if (plainTextBody != null && !plainTextBody.isBlank()) {
            message.put("TextPart", plainTextBody);
        }

        Map<String, Object> payload = Map.of("Messages", List.of(message));

        final String jsonBody;
        try {
            jsonBody = mapper.writeValueAsString(payload);
        } catch (IOException e) {
            log.error("[MAILJET SERIALIZATION ERROR] Impossible de sérialiser le payload pour <{}> : {}",
                    sanitizedTo, sanitizeErrorMessage(e));
            throw new MailjetDeliveryException(
                    "Impossible de sérialiser la requête Mailjet",
                    0,
                    false,
                    MailjetErrorType.SERIALIZATION_ERROR,
                    e
            );
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Basic " + basicToken);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "ClassLink-Backend/1.0");

        log.info("[MAILJET HTTP START] endpoint={} | from={} | to={}", apiUri, sender.email(), sanitizedTo);

        final HttpExchangeResult response;
        try {
            response = transport.execute(apiUri, headers, jsonBody);
        } catch (HttpTimeoutException e) {
            String msg = "Délai d'attente dépassé vers Mailjet API : " + sanitizeErrorMessage(e);
            log.warn("[MAILJET TIMEOUT] to={} | detail={}", sanitizedTo, msg);
            throw new MailjetDeliveryException(msg, 0, true, MailjetErrorType.NETWORK_TIMEOUT, e);
        } catch (IOException e) {
            String msg = "Erreur réseau vers Mailjet API : " + sanitizeErrorMessage(e);
            log.warn("[MAILJET NETWORK ERROR] to={} | detail={}", sanitizedTo, msg);
            throw new MailjetDeliveryException(msg, 0, true, MailjetErrorType.NETWORK_ERROR, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[MAILJET INTERRUPTED] Envoi interrompu vers <{}>", sanitizedTo);
            throw new MailjetDeliveryException(
                    "Envoi email Mailjet interrompu",
                    0,
                    false,
                    MailjetErrorType.INTERRUPTED,
                    e
            );
        }

        int status = response.statusCode();
        String body = response.body() != null ? response.body() : "";
        log.info("[MAILJET HTTP RESPONSE] status={} | to={}", status, sanitizedTo);

        if (status >= 200 && status < 300) {
            MailjetSendResult result = parseAndVerifySuccessResponse(body, status, sanitizedTo, sender.email());
            log.info("[MAILJET ACCEPTED] httpStatus={} | messageStatus={} | messageId={} | messageUuid={} | to={} | from={} "
                            + "(Note: HTTP 200 confirme l'acceptation API Mailjet, vérifiez les événements de livraison dans le dashboard Mailjet)",
                    result.httpStatus(),
                    result.messageStatus(),
                    result.messageId(),
                    result.messageUuid(),
                    result.recipientEmail(),
                    result.senderEmail());
            return result;
        }

        String apiErrorDetail = sanitizeString(extractErrorDetail(body, status));

        if (status == 401) {
            log.error("[MAILJET AUTH ERROR] HTTP 401 Unauthorized | to={} | detail={}", sanitizedTo, apiErrorDetail);
            throw new MailjetDeliveryException(
                    "Authentification Mailjet refusée (HTTP 401) : " + apiErrorDetail,
                    401,
                    false,
                    MailjetErrorType.HTTP_401_UNAUTHORIZED
            );
        }
        if (status == 403) {
            log.error("[MAILJET FORBIDDEN] HTTP 403 Forbidden | to={} | detail={}", sanitizedTo, apiErrorDetail);
            throw new MailjetDeliveryException(
                    "Autorisation Mailjet refusée (HTTP 403) : " + apiErrorDetail,
                    403,
                    false,
                    MailjetErrorType.HTTP_403_FORBIDDEN
            );
        }
        if (status == 400 || status == 422) {
            log.error("[MAILJET BAD REQUEST] HTTP {} | from={} | to={} | detail={}",
                    status, sender.email(), sanitizedTo, apiErrorDetail);
            throw new MailjetDeliveryException(
                    "Requête ou expéditeur invalide Mailjet (HTTP " + status + ") : " + apiErrorDetail,
                    status,
                    false,
                    MailjetErrorType.HTTP_400_BAD_REQUEST
            );
        }
        if (status == 429) {
            log.warn("[MAILJET RATE LIMIT] HTTP 429 | to={} | detail={}", sanitizedTo, apiErrorDetail);
            throw new MailjetDeliveryException(
                    "Limite de débit Mailjet atteinte (HTTP 429) : " + apiErrorDetail,
                    429,
                    true,
                    MailjetErrorType.HTTP_429_RATE_LIMITED
            );
        }
        if (status >= 500) {
            log.warn("[MAILJET SERVER ERROR] HTTP {} | to={} | detail={}", status, sanitizedTo, apiErrorDetail);
            throw new MailjetDeliveryException(
                    "Erreur serveur Mailjet (HTTP " + status + ") : " + apiErrorDetail,
                    status,
                    true,
                    MailjetErrorType.HTTP_5XX_SERVER_ERROR
            );
        }

        log.error("[MAILJET HTTP ERROR] HTTP {} | to={} | detail={}", status, sanitizedTo, apiErrorDetail);
        throw new MailjetDeliveryException(
                "Erreur Mailjet API (HTTP " + status + ") : " + apiErrorDetail,
                status,
                false,
                MailjetErrorType.UNKNOWN_HTTP_ERROR
        );
    }

    private MailjetSendResult parseAndVerifySuccessResponse(String responseBody,
                                                            int status,
                                                            String toEmail,
                                                            String senderEmail) {
        if (responseBody == null || responseBody.isBlank()) {
            log.error("[MAILJET MESSAGE ERROR] Réponse HTTP {} vide de Mailjet pour <{}>", status, toEmail);
            throw new MailjetDeliveryException(
                    "Réponse Mailjet vide malgré HTTP " + status,
                    status,
                    false,
                    MailjetErrorType.MESSAGE_LEVEL_ERROR
            );
        }

        final JsonNode root;
        try {
            root = mapper.readTree(responseBody);
        } catch (Exception e) {
            String safeSnippet = sanitizeString(responseBody);
            log.error("[MAILJET PARSE ERROR] Réponse JSON Mailjet invalide (HTTP {}) pour <{}> : {}",
                    status, toEmail, safeSnippet);
            throw new MailjetDeliveryException(
                    "Réponse JSON Mailjet invalide (HTTP " + status + ") : " + safeSnippet,
                    status,
                    false,
                    MailjetErrorType.MESSAGE_LEVEL_ERROR,
                    e
            );
        }

        JsonNode messages = root.get("Messages");
        if (messages == null || !messages.isArray() || messages.isEmpty()) {
            String detail = sanitizeString(extractErrorDetail(responseBody, status));
            log.error("[MAILJET MESSAGE ERROR] Aucun objet Messages dans la réponse HTTP {} pour <{}> : {}",
                    status, toEmail, detail);
            throw new MailjetDeliveryException(
                    "Réponse Mailjet sans statut de message (HTTP " + status + ") : " + detail,
                    status,
                    false,
                    MailjetErrorType.MESSAGE_LEVEL_ERROR
            );
        }

        String resolvedMessageStatus = "unknown";
        String resolvedMessageId = "accepted";
        String resolvedMessageUuid = "";

        for (JsonNode msgNode : messages) {
            String msgStatus = msgNode.hasNonNull("Status") ? msgNode.get("Status").asText("").trim() : "";
            JsonNode errors = msgNode.get("Errors");
            boolean hasErrors = errors != null && errors.isArray() && !errors.isEmpty();

            if (!"success".equalsIgnoreCase(msgStatus) || hasErrors) {
                String detail = sanitizeString(extractErrorDetailFromMessageNode(msgNode, responseBody, status));
                log.error("[MAILJET MESSAGE REJECTED] httpStatus={} | messageStatus={} | to={} | detail={}",
                        status, msgStatus.isEmpty() ? "missing" : msgStatus, toEmail, detail);
                throw new MailjetDeliveryException(
                        "Rejet Mailjet (HTTP " + status + ") : " + detail,
                        status,
                        false,
                        MailjetErrorType.MESSAGE_LEVEL_ERROR
                );
            }

            resolvedMessageStatus = msgStatus;
            JsonNode toArray = msgNode.get("To");
            if (toArray != null && toArray.isArray() && !toArray.isEmpty()) {
                JsonNode recipient = toArray.get(0);
                if (recipient.hasNonNull("MessageID") && "accepted".equals(resolvedMessageId)) {
                    resolvedMessageId = recipient.get("MessageID").asText();
                }
                if (recipient.hasNonNull("MessageUUID") && resolvedMessageUuid.isEmpty()) {
                    resolvedMessageUuid = recipient.get("MessageUUID").asText();
                    if ("accepted".equals(resolvedMessageId)) {
                        resolvedMessageId = resolvedMessageUuid;
                    }
                }
            }
        }

        return new MailjetSendResult(
                status,
                resolvedMessageStatus,
                resolvedMessageId,
                resolvedMessageUuid,
                toEmail,
                senderEmail
        );
    }

    private String extractErrorDetailFromMessageNode(JsonNode msgNode, String fullBody, int status) {
        if (msgNode != null) {
            JsonNode errors = msgNode.get("Errors");
            if (errors != null && errors.isArray() && !errors.isEmpty()) {
                JsonNode err = errors.get(0);
                String code = err.hasNonNull("ErrorCode") ? err.get("ErrorCode").asText().trim() : "";
                String msg = err.hasNonNull("ErrorMessage") ? err.get("ErrorMessage").asText().trim() : "";
                String formatted = formatCodeAndMessage(code, msg);
                if (!formatted.isEmpty()) {
                    return formatted;
                }
            }
        }
        return extractErrorDetail(fullBody, status);
    }

    private String extractErrorDetail(String responseBody, int status) {
        if (responseBody == null || responseBody.isBlank()) {
            return "HTTP " + status;
        }
        try {
            JsonNode root = mapper.readTree(responseBody);
            String topCode = root.hasNonNull("ErrorCode") ? root.get("ErrorCode").asText().trim() : "";
            String topMsg = root.hasNonNull("ErrorMessage") ? root.get("ErrorMessage").asText().trim() : "";
            String top = formatCodeAndMessage(topCode, topMsg);
            if (!top.isEmpty()) {
                return top;
            }
            JsonNode messages = root.get("Messages");
            if (messages != null && messages.isArray() && !messages.isEmpty()) {
                JsonNode errors = messages.get(0).get("Errors");
                if (errors != null && errors.isArray() && !errors.isEmpty()) {
                    JsonNode err = errors.get(0);
                    String code = err.hasNonNull("ErrorCode") ? err.get("ErrorCode").asText().trim() : "";
                    String msg = err.hasNonNull("ErrorMessage") ? err.get("ErrorMessage").asText().trim() : "";
                    String formatted = formatCodeAndMessage(code, msg);
                    if (!formatted.isEmpty()) {
                        return formatted;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[MAILJET ERROR PARSE] Réponse d'erreur non-JSON pour HTTP {} : {}", status, e.getMessage());
        }
        return responseBody.trim();
    }

    private static String formatCodeAndMessage(String code, String message) {
        if (!code.isEmpty() && !message.isEmpty()) {
            return code + " - " + message;
        }
        return !message.isEmpty() ? message : code;
    }

    public String sanitizeErrorMessage(Throwable error) {
        if (error == null) {
            return "Erreur Mailjet inconnue";
        }
        String msg = error.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = error.getClass().getSimpleName();
        }
        return sanitizeString(msg);
    }

    private String sanitizeString(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Erreur Mailjet inconnue";
        }
        String sanitized = raw;
        if (!apiKey.isEmpty()) {
            sanitized = sanitized.replace(apiKey, "***");
        }
        if (!secretKey.isEmpty()) {
            sanitized = sanitized.replace(secretKey, "***");
        }
        if (!basicToken.isEmpty()) {
            sanitized = sanitized.replace(basicToken, "***");
        }
        sanitized = BASIC_AUTH_PATTERN.matcher(sanitized).replaceAll("Basic ***");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer ***");
        return sanitized.length() > 300 ? sanitized.substring(0, 300) : sanitized;
    }

    @Override
    public String toString() {
        return "MailjetEmailSender{apiUri=" + apiUri + ", mailFrom='" + mailFrom + "', configured=" + isConfigured() + "}";
    }
}
