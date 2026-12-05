package xakariya.classlink.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.PreferenceNotification;
import xakariya.classlink.domain.model.Utilisateur;
import xakariya.classlink.repository.PreferenceNotificationRepository;
import xakariya.classlink.repository.UtilisateurRepository;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Authentication itself (email/password, tokens) is delegated to Firebase Authentication.
 * This service manages the application-side user profile, keyed by the Firebase uid,
 * and sends transactional welcome / password-reset emails through Google Apps Script + Gmail.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Duration PASSWORD_RESET_COOLDOWN = Duration.ofSeconds(60);

    private final UtilisateurRepository utilisateurRepository;
    private final PreferenceNotificationRepository preferenceRepository;
    private final GoogleAppsScriptEmailSender emailSender;
    private final EmailTemplateService emailTemplateService;
    private final String frontendUrl;
    private final ConcurrentHashMap<String, Instant> passwordResetCooldowns = new ConcurrentHashMap<>();

    @Autowired
    public AuthService(UtilisateurRepository utilisateurRepository,
                       PreferenceNotificationRepository preferenceRepository,
                       GoogleAppsScriptEmailSender emailSender,
                       EmailTemplateService emailTemplateService,
                       @Value("${app.frontend-url:http://localhost:4200}") String frontendUrl) {
        this.utilisateurRepository = utilisateurRepository;
        this.preferenceRepository = preferenceRepository;
        this.emailSender = emailSender;
        this.emailTemplateService = emailTemplateService;
        this.frontendUrl = frontendUrl != null ? frontendUrl.trim() : "http://localhost:4200";
    }

    public AuthService(UtilisateurRepository utilisateurRepository,
                       PreferenceNotificationRepository preferenceRepository) {
        this(utilisateurRepository, preferenceRepository, null, new EmailTemplateService(), "http://localhost:4200");
    }

    /** Creates the profile and database notification preferences of a registered Firebase user (idempotent). */
    public Utilisateur inscrire(String uid, String nom, String prenom, String email) {
        if (nom == null || nom.isBlank() || prenom == null || prenom.isBlank()) {
            throw new IllegalArgumentException("Le nom et le prénom sont requis");
        }
        String normalizedEmail = email == null ? "" : email.trim().toLowerCase();
        Optional<Utilisateur> existing = utilisateurRepository.findById(uid);
        if (existing.isPresent()) {
            Utilisateur found = existing.get();
            if (!found.isEmailVerified()) {
                found.setEmailVerified(true);
                found = utilisateurRepository.save(found);
            }
            if ((found.getEmail() == null || found.getEmail().isBlank()) && !normalizedEmail.isEmpty()) {
                found.setEmail(normalizedEmail);
                found = utilisateurRepository.save(found);
            }
            initPreferencesInDatabaseIfEmpty(uid);
            // Retry the welcome email for legacy profiles or previous failed deliveries.
            if (!found.isWelcomeEmailSent()) {
                found = sendWelcomeEmailIfPossible(found);
            }
            return found;
        }
        Utilisateur u = new Utilisateur();
        u.setId(uid);
        u.setNom(nom.trim());
        u.setPrenom(prenom.trim());
        u.setEmail(normalizedEmail);
        u.setEmailVerified(true);
        u.setDateCreation(LocalDateTime.now());
        Utilisateur saved = utilisateurRepository.save(u);
        initPreferencesInDatabaseIfEmpty(uid);

        return sendWelcomeEmailIfPossible(saved);
    }

    /**
     * Sends the welcome email until Google Apps Script confirms acceptance.
     * The persisted flag prevents duplicate messages after successful delivery,
     * while allowing a later /register retry when an earlier attempt failed.
     */
    private synchronized Utilisateur sendWelcomeEmailIfPossible(Utilisateur user) {
        if (user.isWelcomeEmailSent()) {
            return user;
        }
        if (emailSender == null || emailTemplateService == null) {
            log.warn("[AUTH EMAIL] Sender unavailable; welcome email remains pending for uid={}", user.getId());
            return user;
        }
        String toEmail = user.getEmail();
        if (!emailSender.isValidRecipientEmail(toEmail)) {
            log.warn("[AUTH EMAIL] Invalid recipient; welcome email remains pending for uid={} email={}",
                    user.getId(), toEmail);
            return user;
        }

        log.info("[AUTH EMAIL] Welcome email attempt | uid={} | to={} | configured={}",
                user.getId(), toEmail, emailSender.isConfigured());
        try {
            String subject = emailTemplateService.buildWelcomeSubject();
            String html = emailTemplateService.buildWelcomeHtmlEmail(user.getNomComplet(), frontendUrl);
            GoogleAppsScriptEmailSender.EmailSendResult result =
                    emailSender.sendHtmlEmailWithRetry(toEmail, subject, html);
            user.setWelcomeEmailSent(true);
            Utilisateur updated = utilisateurRepository.save(user);
            log.info("[AUTH EMAIL SENT] Welcome email accepted and recorded (requestId={}, httpStatus={}) uid={} <{}>",
                    result.requestId(), result.httpStatus(), user.getId(), toEmail);
            return updated;
        } catch (GoogleAppsScriptEmailSender.EmailDeliveryException e) {
            log.error("[AUTH EMAIL FAILED] Welcome email failed; it will be retried on next registration call | uid={} <{}> | requestId={} | errorType={} | httpStatus={} | detail={}",
                    user.getId(), toEmail, e.getRequestId(), e.getErrorType(), e.getStatusCode(),
                    emailSender.sanitizeErrorMessage(e));
            return user;
        } catch (Exception e) {
            log.error("[AUTH EMAIL FAILED] Unexpected welcome email error; it will be retried on next registration call | uid={} <{}> : {}",
                    user.getId(), toEmail, emailSender.sanitizeErrorMessage(e));
            return user;
        }
    }

    /**
     * Retries a welcome email for the authenticated user's profile.
     * A previously accepted welcome email is not sent again.
     */
    public boolean retryWelcomeEmail(String uid, String tokenEmail) {
        Optional<Utilisateur> profile = utilisateurRepository.findById(uid);
        if (profile.isEmpty()) {
            log.warn("[AUTH EMAIL RETRY] No ClassLink profile found for uid={}", uid);
            return false;
        }
        Utilisateur user = profile.get();
        if ((user.getEmail() == null || user.getEmail().isBlank())
                && tokenEmail != null && !tokenEmail.isBlank()) {
            user.setEmail(tokenEmail.trim().toLowerCase());
            user = utilisateurRepository.save(user);
        }
        if (user.isWelcomeEmailSent()) {
            log.info("[AUTH EMAIL RETRY] Welcome email already confirmed for uid={}", uid);
            return true;
        }
        Utilisateur updated = sendWelcomeEmailIfPossible(user);
        return updated.isWelcomeEmailSent();
    }

    /**
     * Sends a password-reset assistance email through Google Apps Script + Gmail when the email belongs
     * to a registered ClassLink profile (never acts as an open relay and never leaks account existence).
     *
     * @return true if Google Apps Script confirmed email acceptance, false if skipped or failed
     */
    public boolean requestPasswordReset(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) {
            throw new IllegalArgumentException("L'adresse email est requise");
        }
        String normalizedEmail = rawEmail.trim().toLowerCase();
        if (emailSender != null && !emailSender.isValidRecipientEmail(normalizedEmail)) {
            throw new IllegalArgumentException("Adresse email invalide");
        }

        boolean configured = emailSender != null && emailSender.isConfigured();
        log.info("[PASSWORD RESET] Email requested | to={} | configured={}", normalizedEmail, configured);

        Optional<Utilisateur> userOpt = utilisateurRepository.findByEmail(normalizedEmail);
        if (userOpt.isEmpty()) {
            log.info("[PASSWORD RESET SKIPPED] Aucun profil ClassLink trouvé pour <{}> (aucun email envoyé).",
                    normalizedEmail);
            return false;
        }

        Instant now = Instant.now();
        Instant lastSent = passwordResetCooldowns.get(normalizedEmail);
        if (lastSent != null && Duration.between(lastSent, now).compareTo(PASSWORD_RESET_COOLDOWN) < 0) {
            log.warn("[PASSWORD RESET THROTTLED] Délai de 60s actif pour <{}>.", normalizedEmail);
            return false;
        }

        if (emailSender == null) {
            log.error("[PASSWORD RESET FAILED] GoogleAppsScriptEmailSender non configuré pour <{}>.", normalizedEmail);
            return false;
        }

        Utilisateur user = userOpt.get();
        String recipientName = !user.getNomComplet().isBlank() ? user.getNomComplet() : "Utilisateur";
        String subject = emailTemplateService.buildPasswordResetSubject();
        String html = emailTemplateService.buildPasswordResetHtmlEmail(recipientName, frontendUrl);

        try {
            GoogleAppsScriptEmailSender.EmailSendResult result =
                    emailSender.sendHtmlEmailWithRetry(normalizedEmail, subject, html);
            passwordResetCooldowns.put(normalizedEmail, now);
            log.info("[PASSWORD RESET SENT] Email accepté (requestId={}, httpStatus={}, message={}) pour <{}>",
                    result.requestId(), result.httpStatus(), result.providerMessage(), normalizedEmail);
            return true;
        } catch (GoogleAppsScriptEmailSender.EmailDeliveryException e) {
            log.error("[PASSWORD RESET FAILED] Échec Google Apps Script pour <{}> | requestId={} | errorType={} | httpStatus={} | detail={}",
                    normalizedEmail, e.getRequestId(), e.getErrorType(), e.getStatusCode(),
                    emailSender.sanitizeErrorMessage(e));
            return false;
        } catch (Exception e) {
            log.error("[PASSWORD RESET FAILED] Erreur inattendue pour <{}> : {}",
                    normalizedEmail, emailSender.sanitizeErrorMessage(e));
            return false;
        }
    }

    private void initPreferencesInDatabaseIfEmpty(String utilisateurId) {
        if (preferenceRepository.findByUtilisateurId(utilisateurId).isEmpty()) {
            for (TypeNotification type : TypeNotification.values()) {
                PreferenceNotification pref = new PreferenceNotification();
                pref.setUtilisateurId(utilisateurId);
                pref.setType(type);
                preferenceRepository.save(pref);
            }
        }
    }

    public Optional<Utilisateur> getUtilisateurCourant(String id) {
        return getUtilisateurCourant(id, null);
    }

    public Optional<Utilisateur> getUtilisateurCourant(String id, String tokenEmail) {
        Optional<Utilisateur> opt = utilisateurRepository.findById(id);
        if (opt.isPresent() && tokenEmail != null && !tokenEmail.isBlank()) {
            Utilisateur u = opt.get();
            boolean changed = false;
            boolean newlyVerified = !u.isEmailVerified();
            if (u.getEmail() == null || u.getEmail().isBlank()) {
                u.setEmail(tokenEmail.trim().toLowerCase());
                changed = true;
            }
            if (newlyVerified) {
                u.setEmailVerified(true);
                changed = true;
            }
            if (changed) {
                u = utilisateurRepository.save(u);
            }
            // Legacy profiles receive their welcome email only after a verified Firebase token reaches /me.
            if (newlyVerified && !u.isWelcomeEmailSent()) {
                u = sendWelcomeEmailIfPossible(u);
            }
            return Optional.of(u);
        }
        return opt;
    }
}
