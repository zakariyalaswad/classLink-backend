package xakariya.classlink.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import xakariya.classlink.domain.model.Utilisateur;
import xakariya.classlink.dto.Dtos.ForgotPasswordRequest;
import xakariya.classlink.dto.Dtos.RegisterRequest;
import xakariya.classlink.service.AuthService;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Login/password handling is done by Firebase Auth; the API only receives Firebase ID tokens. */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final int FORGOT_PWD_MAX_PER_WINDOW = 5;
    private static final Duration FORGOT_PWD_WINDOW = Duration.ofMinutes(15);
    private static final Duration WELCOME_RETRY_COOLDOWN = Duration.ofSeconds(60);

    private final AuthService authService;
    private final ConcurrentHashMap<String, Deque<Instant>> forgotPasswordRateLimits = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> welcomeRetryCooldowns = new ConcurrentHashMap<>();

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /** Called once after a Firebase sign-up to create the application profile. */
    @PostMapping("/register")
    public ResponseEntity<?> register(@AuthenticationPrincipal Jwt jwt, @RequestBody RegisterRequest req) {
        try {
            if (jwt == null || !Boolean.TRUE.equals(jwt.getClaim("email_verified"))) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of("error", "Veuillez vérifier votre adresse email avant de créer votre profil ClassLink."));
            }
            Utilisateur u = authService.inscrire(jwt.getSubject(), req.nom, req.prenom, jwt.getClaimAsString("email"));
            return ResponseEntity.ok(u);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Allows a signed-in user to retry a welcome email that was not previously accepted.
     * Firebase authentication is required; requests are rate-limited per UID.
     */
    @PostMapping("/resend-welcome")
    public ResponseEntity<?> resendWelcomeEmail(@AuthenticationPrincipal Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("success", false, "message", "Authentification requise."));
        }
        String uid = jwt.getSubject();
        Instant now = Instant.now();
        Instant lastAttempt = welcomeRetryCooldowns.get(uid);
        if (lastAttempt != null && Duration.between(lastAttempt, now).compareTo(WELCOME_RETRY_COOLDOWN) < 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("success", false, "message", "Réessayez dans 60 secondes."));
        }
        welcomeRetryCooldowns.put(uid, now);
        boolean accepted = authService.retryWelcomeEmail(uid, jwt.getClaimAsString("email"));
        if (!accepted) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("success", false, "message", "L'envoi du mail de bienvenue a échoué. Consultez les logs Render."));
        }
        return ResponseEntity.ok(Map.of("success", true,
                "message", "Email de bienvenue déjà envoyé ou accepté par Google Apps Script."));
    }

    @GetMapping("/me")
    public ResponseEntity<?> me(@AuthenticationPrincipal Jwt jwt) {
        if (jwt == null || !Boolean.TRUE.equals(jwt.getClaim("email_verified"))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "Veuillez vérifier votre adresse email avant d'accéder au profil ClassLink."));
        }
        String userId = jwt.getSubject();
        String tokenEmail = jwt.getClaimAsString("email");
        return authService.getUtilisateurCourant(userId, tokenEmail)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * Public password-reset assistance endpoint: rate-limited per IP and per email,
     * never leaks whether an account exists, and dispatches a Google Apps Script + Gmail email for known users.
     */
    @PostMapping("/forgot-password")
    public ResponseEntity<?> forgotPassword(@RequestBody(required = false) ForgotPasswordRequest req,
                                            HttpServletRequest httpReq) {
        String clientIp = extractClientIp(httpReq);
        if (isRateLimited(clientIp)) {
            log.warn("[PASSWORD RESET RATE LIMIT] Trop de tentatives depuis IP={}", clientIp);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Trop de demandes de réinitialisation. Réessayez dans quelques minutes."));
        }
        if (req == null || req.email == null || req.email.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "L'adresse email est requise."));
        }
        try {
            authService.requestPasswordReset(req.email);
            return ResponseEntity.ok(Map.of(
                    "message",
                    "Si un compte existe pour cette adresse, un email de réinitialisation a été envoyé."
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    private boolean isRateLimited(String clientIp) {
        Instant now = Instant.now();
        Instant cutoff = now.minus(FORGOT_PWD_WINDOW);
        Deque<Instant> timestamps = forgotPasswordRateLimits.computeIfAbsent(clientIp, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst().isBefore(cutoff)) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= FORGOT_PWD_MAX_PER_WINDOW) {
                return true;
            }
            timestamps.addLast(now);
            return false;
        }
    }

    private static String extractClientIp(HttpServletRequest req) {
        if (req == null) return "unknown";
        String forwarded = req.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String remote = req.getRemoteAddr();
        return remote != null ? remote : "unknown";
    }
}
