package xakariya.classlink.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Delivers ClassLink transactional notification emails over HTTPS (port 443) via the Mailjet Send API v3.1.
 * Never exposes API keys, secret keys, or authorization headers in logs or persisted error messages.
 */
@Service
public class MailjetEmailSender {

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

    public static class MailjetDeliveryException extends RuntimeException {
        private final int statusCode;
        private final boolean retryable;

        public MailjetDeliveryException(String message, int statusCode, boolean retryable) {
            super(message);
            this.statusCode = statusCode;
            this.retryable = retryable;
        }

        public MailjetDeliveryException(String message, int statusCode, boolean retryable, Throwable cause) {
            super(message, cause);
            this.statusCode = statusCode;
            this.retryable = retryable;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public boolean isRetryable() {
            return retryable;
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
    }

    public MailjetEmailSender(String apiKey,
                              String secretKey,
                              String mailFrom,
                              String apiUrl,
                              HttpTransport transport) {
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.secretKey = secretKey != null ? secretKey.trim() : "";
        this.basicToken = (!this.apiKey.isEmpty() || !this.secretKey.isEmpty())
                ? Base64.getEncoder().encodeToString((this.apiKey + ":" + this.secretKey).getBytes(StandardCharsets.UTF_8))
                : "";
        this.mailFrom = mailFrom != null ? mailFrom.trim() : "";
        String resolvedUrl = (apiUrl != null && !apiUrl.isBlank()) ? apiUrl.trim() : DEFAULT_MAILJET_API_URL;
        this.apiUri = validateAndParseUri(resolvedUrl);
        this.transport = transport != null ? transport : buildDefaultHttpTransport();
    }

    private static HttpTransport buildDefaultHttpTransport() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        return (uri, headers, jsonBody) -> {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            headers.forEach(builder::header);
            HttpResponse<String> response = client.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            return new HttpExchangeResult(response.statusCode(), response.body());
        };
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

    public boolean isValidSenderAddress(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        String trimmed = candidate.trim();
        if (trimmed.contains("..")) {
            return false;
        }
        if (SIMPLE_EMAIL_PATTERN.matcher(trimmed).matches()) {
            return true;
        }
        Matcher m = DISPLAY_NAME_EMAIL_PATTERN.matcher(trimmed);
        return m.matches() && !m.group(1).trim().isEmpty() && !m.group(2).contains("..");
    }

    public SenderIdentity resolveSenderIdentity() {
        if (mailFrom.isEmpty()) {
            throw new MailjetDeliveryException("Configuration Mailjet incomplète (MAIL_FROM manquant)", 0, false);
        }
        if (!isValidSenderAddress(mailFrom)) {
            throw new MailjetDeliveryException("Adresse d'expéditeur MAIL_FROM invalide : " + mailFrom, 0, false);
        }
        Matcher m = DISPLAY_NAME_EMAIL_PATTERN.matcher(mailFrom);
        if (m.matches()) {
            String name = m.group(1).trim();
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
        if (apiKey.isEmpty()) {
            throw new MailjetDeliveryException("Mailjet API non configurée (MAILJET_API_KEY manquante)", 0, false);
        }
        if (secretKey.isEmpty()) {
            throw new MailjetDeliveryException("Mailjet API non configurée (MAILJET_SECRET_KEY manquante)", 0, false);
        }
        SenderIdentity sender = resolveSenderIdentity();
        if (toEmail == null || toEmail.isBlank()) {
            throw new MailjetDeliveryException("Adresse email destinataire manquante", 0, false);
        }

        Map<String, Object> fromObj = new LinkedHashMap<>();
        fromObj.put("Email", sender.email());
        fromObj.put("Name", sender.name());

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("From", fromObj);
        message.put("To", List.of(Map.of("Email", toEmail.trim())));
        message.put("Subject", subject != null ? subject : "");
        message.put("HTMLPart", htmlBody != null ? htmlBody : "");
        if (plainTextBody != null && !plainTextBody.isBlank()) {
            message.put("TextPart", plainTextBody);
        }

        Map<String, Object> payload = Map.of("Messages", List.of(message));

        final String jsonBody;
        try {
            jsonBody = mapper.writeValueAsString(payload);
        } catch (IOException e) {
            throw new MailjetDeliveryException("Impossible de sérialiser la requête Mailjet", 0, false, e);
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Basic " + basicToken);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        headers.put("User-Agent", "ClassLink-Backend/1.0");

        final HttpExchangeResult response;
        try {
            response = transport.execute(apiUri, headers, jsonBody);
        } catch (HttpTimeoutException e) {
            throw new MailjetDeliveryException(
                    "Délai d'attente dépassé vers Mailjet API : " + sanitizeErrorMessage(e), 0, true, e);
        } catch (IOException e) {
            throw new MailjetDeliveryException(
                    "Erreur réseau vers Mailjet API : " + sanitizeErrorMessage(e), 0, true, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MailjetDeliveryException("Envoi email Mailjet interrompu", 0, false, e);
        }

        int status = response.statusCode();
        String body = response.body() != null ? response.body() : "";

        if (status >= 200 && status < 300) {
            checkMessageLevelError(body, status);
            return extractMessageId(body);
        }

        String apiErrorDetail = sanitizeString(extractErrorDetail(body, status));

        if (status == 401 || status == 403) {
            throw new MailjetDeliveryException(
                    "Authentification ou autorisation Mailjet refusée (HTTP " + status + ") : " + apiErrorDetail,
                    status,
                    false
            );
        }
        if (status == 400 || status == 422) {
            throw new MailjetDeliveryException(
                    "Requête ou expéditeur invalide Mailjet (HTTP " + status + ") : " + apiErrorDetail,
                    status,
                    false
            );
        }
        if (status == 429) {
            throw new MailjetDeliveryException(
                    "Limite de débit Mailjet atteinte (HTTP 429) : " + apiErrorDetail,
                    429,
                    true
            );
        }
        if (status >= 500) {
            throw new MailjetDeliveryException(
                    "Erreur serveur Mailjet (HTTP " + status + ") : " + apiErrorDetail,
                    status,
                    true
            );
        }
        throw new MailjetDeliveryException(
                "Erreur Mailjet API (HTTP " + status + ") : " + apiErrorDetail,
                status,
                false
        );
    }

    private void checkMessageLevelError(String responseBody, int status) {
        if (responseBody == null || responseBody.isBlank()) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(responseBody);
            JsonNode messages = root.get("Messages");
            if (messages != null && messages.isArray() && !messages.isEmpty()) {
                JsonNode first = messages.get(0);
                String msgStatus = first.hasNonNull("Status") ? first.get("Status").asText("") : "";
                if ("error".equalsIgnoreCase(msgStatus)) {
                    String detail = sanitizeString(extractErrorDetail(responseBody, status));
                    throw new MailjetDeliveryException(
                            "Rejet Mailjet (HTTP " + status + ") : " + detail,
                            status,
                            false
                    );
                }
            }
        } catch (MailjetDeliveryException e) {
            throw e;
        } catch (Exception ignored) {
        }
    }

    private String extractMessageId(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "accepted";
        }
        try {
            JsonNode root = mapper.readTree(responseBody);
            JsonNode messages = root.get("Messages");
            if (messages != null && messages.isArray() && !messages.isEmpty()) {
                JsonNode to = messages.get(0).get("To");
                if (to != null && to.isArray() && !to.isEmpty()) {
                    JsonNode recipient = to.get(0);
                    if (recipient.hasNonNull("MessageID")) {
                        return recipient.get("MessageID").asText();
                    }
                    if (recipient.hasNonNull("MessageUUID")) {
                        return recipient.get("MessageUUID").asText();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "accepted";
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
        } catch (Exception ignored) {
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
