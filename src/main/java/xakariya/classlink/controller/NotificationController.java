package xakariya.classlink.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import xakariya.classlink.domain.model.Notification;
import xakariya.classlink.service.NotificationService;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private final NotificationService notificationService;
    private final String mailTestTo;

    public NotificationController(NotificationService notificationService,
                                  @Value("${app.email.test-to:}") String mailTestTo) {
        this.notificationService = notificationService;
        this.mailTestTo = mailTestTo != null ? mailTestTo.trim() : "";
    }

    @GetMapping
    public ResponseEntity<List<Notification>> getNotifications(
            @AuthenticationPrincipal(expression = "subject") String userId,
            @RequestParam(required = false, defaultValue = "false") boolean unreadOnly) {
        if (unreadOnly) {
            return ResponseEntity.ok(notificationService.consulterNotificationsNonLues(userId));
        }
        return ResponseEntity.ok(notificationService.consulterNotifications(userId));
    }

    @PutMapping("/{id}/read")
    public ResponseEntity<?> markAsRead(@PathVariable String id,
                                        @AuthenticationPrincipal(expression = "subject") String userId) {
        notificationService.marquerCommeLu(id, userId);
        return ResponseEntity.ok(Map.of("message", "Notification marquée comme lue"));
    }

    @PostMapping("/mark-all-read")
    public ResponseEntity<?> markAllAsRead(
            @AuthenticationPrincipal(expression = "subject") String userId) {
        notificationService.marquerToutesCommeLues(userId);
        return ResponseEntity.ok(Map.of("message", "Toutes les notifications ont été marquées comme lues"));
    }

    @PostMapping("/{id}/retry-email")
    public ResponseEntity<?> retryEmail(@PathVariable String id,
                                        @AuthenticationPrincipal(expression = "subject") String userId) {
        Notification updated = notificationService.retryFailedEmail(id, userId);
        return ResponseEntity.ok(updated);
    }

    @PostMapping("/test-email")
    public ResponseEntity<?> sendSmokeTestEmail(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) String to) {
        String userId = jwt.getSubject();
        String ownEmail = jwt.getClaimAsString("email");
        String target = mailTestTo;
        if (to != null && !to.isBlank()) {
            // Prevent the endpoint from being used as an open mail relay: only the user's own address is accepted.
            if (ownEmail == null || !to.trim().equalsIgnoreCase(ownEmail.trim())) {
                return ResponseEntity.status(403).body(Map.of("error", "Vous ne pouvez envoyer un email de test qu'à votre propre adresse"));
            }
            target = to.trim();
        }
        return ResponseEntity.ok(notificationService.sendSmokeTestEmail(userId, target));
    }
}
