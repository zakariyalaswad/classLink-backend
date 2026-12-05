package xakariya.classlink.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import xakariya.classlink.dto.Dtos.TestEmailRequest;
import xakariya.classlink.service.EmailTemplateService;
import xakariya.classlink.service.MailjetEmailSender;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Secured diagnostic endpoint for verifying Mailjet Send API v3.1 HTTPS delivery in deployed environments.
 * Restricted to authorized ADMIN users and rate-limited to prevent abuse or spam.
 */
@RestController
@RequestMapping("/api/email")
public class EmailTestController {

    private static final Logger log = LoggerFactory.getLogger(EmailTestController.class);
    private static final int MAX_REQUESTS_PER_MINUTE = 5;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final MailjetEmailSender mailjetEmailSender;
    private final EmailTemplateService emailTemplateService;
    private final boolean testEndpointEnabled;
    private final Set<String> adminEmails;
    private final String defaultTestTo;
    private final ConcurrentHashMap<String, Deque<Instant>> rateLimits = new ConcurrentHashMap<>();

    public EmailTestController(MailjetEmailSender mailjetEmailSender,
                               EmailTemplateService emailTemplateService,
                               @Value("${app.mail.test-endpoint.enabled:true}") boolean testEndpointEnabled,
                               @Value("${app.mail.admin-emails:zakariyalaswad@gmail.com}") String adminEmailsRaw,
                               @Value("${app.mail.test-to:}") String defaultTestTo) {
        this.mailjetEmailSender = mailjetEmailSender;
        this.emailTemplateService = emailTemplateService;
        this.testEndpointEnabled = testEndpointEnabled;
        this.adminEmails = parseAdminEmails(adminEmailsRaw);
        this.defaultTestTo = defaultTestTo != null ? defaultTestTo.trim() : "";
    }

    @PostMapping("/test")
    public ResponseEntity<Map<String, Object>> sendTestEmail(
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody(required = false) TestEmailRequest body,
            @RequestParam(required = false) String to) {

        if (!testEndpointEnabled) {
            log.warn("[EMAIL TEST BLOCKED] Endpoint /api/email/test désactivé par configuration.");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorPayload(
                    "",
                    "DISABLED",
                    0,
                    "L'endpoint de test email est désactivé sur cet environnement."
            ));
        }

        if (!isAdminCaller(jwt)) {
            String callerUid = jwt != null ? jwt.getSubject() : "anonymous";
            String callerEmail = jwt != null ? jwt.getClaimAsString("email") : "";
            log.warn("[EMAIL TEST FORBIDDEN] Accès refusé à POST /api/email/test pour uid={} email={}",
                    callerUid, callerEmail);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorPayload(
                    "",
                    "FORBIDDEN",
                    0,
                    "Accès réservé aux administrateurs."
            ));
        }

        String callerKey = jwt.getSubject() != null ? jwt.getSubject() : "admin";
        if (isRateLimited(callerKey)) {
            log.warn("[EMAIL TEST RATE LIMIT] Limite atteinte pour callerUid={}", callerKey);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(errorPayload(
                    "",
                    "RATE_LIMITED",
                    429,
                    "Trop de requêtes de test email. Attendez 1 minute avant de réessayer."
            ));
        }

        String candidateTo = (body != null && body.to != null && !body.to.isBlank())
                ? body.to.trim()
                : (to != null && !to.isBlank() ? to.trim() : defaultTestTo);

        if (!mailjetEmailSender.isValidRecipientEmail(candidateTo)) {
            log.warn("[EMAIL TEST INVALID RECIPIENT] Destinataire manquant ou invalide : '{}'", candidateTo);
            return ResponseEntity.badRequest().body(errorPayload(
                    candidateTo,
                    MailjetEmailSender.MailjetErrorType.INVALID_RECIPIENT.name(),
                    0,
                    "Adresse email destinataire manquante ou invalide (fournissez 'to' ou configurez MAIL_TEST_TO)."
            ));
        }

        log.info("[EMAIL TEST REQUESTED] callerUid={} | to={} | mailjetConfigured={}",
                callerKey, candidateTo, mailjetEmailSender.isConfigured());

        try {
            String subject = emailTemplateService.buildTestSubject();
            String html = emailTemplateService.buildTestHtmlEmail(candidateTo, mailjetEmailSender.getMailFrom());
            String text = emailTemplateService.buildTestPlainTextEmail(candidateTo, mailjetEmailSender.getMailFrom());

            MailjetEmailSender.MailjetSendResult result =
                    mailjetEmailSender.sendHtmlEmailDetailed(candidateTo, subject, html, text);

            Map<String, Object> success = new LinkedHashMap<>();
            success.put("success", true);
            success.put("configured", mailjetEmailSender.isConfigured());
            success.put("recipient", result.recipientEmail());
            success.put("sender", result.senderEmail());
            success.put("httpStatus", result.httpStatus());
            success.put("mailjetStatus", result.messageStatus());
            success.put("messageId", result.messageId());
            success.put("messageUuid", result.messageUuid());
            success.put("deliveryNote",
                    "HTTP 200 signifie que Mailjet a accepté la requête API. Vérifiez l'état de livraison réel (sent/delivered/bounce) dans le tableau de bord Mailjet.");
            return ResponseEntity.ok(success);
        } catch (MailjetEmailSender.MailjetDeliveryException e) {
            String sanitized = mailjetEmailSender.sanitizeErrorMessage(e);
            HttpStatus status = mapFailureStatus(e.getErrorType());
            log.error("[EMAIL TEST FAILED] errorType={} | mailjetHttpStatus={} | to={} | detail={}",
                    e.getErrorType(), e.getStatusCode(), candidateTo, sanitized);
            return ResponseEntity.status(status).body(errorPayload(
                    candidateTo,
                    e.getErrorType().name(),
                    e.getStatusCode(),
                    sanitized
            ));
        }
    }

    private Map<String, Object> errorPayload(String recipient,
                                             String errorType,
                                             int mailjetHttpStatus,
                                             String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("success", false);
        map.put("configured", mailjetEmailSender.isConfigured());
        map.put("missingConfig", mailjetEmailSender.getMissingConfigurationFields());
        map.put("recipient", recipient);
        map.put("errorType", errorType);
        map.put("mailjetHttpStatus", mailjetHttpStatus);
        map.put("error", message);
        return map;
    }

    private static HttpStatus mapFailureStatus(MailjetEmailSender.MailjetErrorType errorType) {
        return switch (errorType) {
            case INVALID_SENDER, INVALID_RECIPIENT, HTTP_400_BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case HTTP_429_RATE_LIMITED -> HttpStatus.TOO_MANY_REQUESTS;
            case MISSING_CONFIGURATION, NETWORK_TIMEOUT, NETWORK_ERROR -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    private boolean isAdminCaller(Jwt jwt) {
        if (jwt == null) {
            return false;
        }
        Object adminClaim = jwt.getClaims().get("admin");
        if (Boolean.TRUE.equals(adminClaim) || "true".equalsIgnoreCase(String.valueOf(adminClaim))) {
            return true;
        }
        String roleClaim = jwt.getClaimAsString("role");
        if (roleClaim != null && "ADMIN".equalsIgnoreCase(roleClaim.trim())) {
            return true;
        }
        String email = jwt.getClaimAsString("email");
        return email != null && adminEmails.contains(email.trim().toLowerCase(Locale.ROOT));
    }

    private boolean isRateLimited(String callerKey) {
        Instant now = Instant.now();
        Instant cutoff = now.minus(RATE_LIMIT_WINDOW);
        Deque<Instant> timestamps = rateLimits.computeIfAbsent(callerKey, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst().isBefore(cutoff)) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= MAX_REQUESTS_PER_MINUTE) {
                return true;
            }
            timestamps.addLast(now);
            return false;
        }
    }

    private static Set<String> parseAdminEmails(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> set = new HashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                set.add(trimmed);
            }
        }
        return Set.copyOf(set);
    }
}
