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
 * and sends transactional welcome / password-reset emails through Mailjet.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final Duration PASSWORD_RESET_COOLDOWN = Duration.ofSeconds(60);

    private final UtilisateurRepository utilisateurRepository;
    private final PreferenceNotificationRepository preferenceRepository;
    private final MailjetEmailSender mailjetEmailSender;
    private final EmailTemplateService emailTemplateService;
    private final String frontendUrl;
    private final ConcurrentHashMap<String, Instant> passwordResetCooldowns = new ConcurrentHashMap<>();

    @Autowired
    public AuthService(UtilisateurRepository utilisateurRepository,
                       PreferenceNotificationRepository preferenceRepository,
                       MailjetEmailSender mailjetEmailSender,
                       EmailTemplateService emailTemplateService,
                       @Value("${app.frontend-url:http://localhost:4200}") String frontendUrl) {
        this.utilisateurRepository = utilisateurRepository;
        this.preferenceRepository = preferenceRepository;
        this.mailjetEmailSender = mailjetEmailSender;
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
            if ((found.getEmail() == null || found.getEmail().isBlank()) && !normalizedEmail.isEmpty()) {
                found.setEmail(normalizedEmail);
                found = utilisateurRepository.save(found);
            }
            initPreferencesInDatabaseIfEmpty(uid);
            return found;
        }
        Utilisateur u = new Utilisateur();
        u.setId(uid);
        u.setNom(nom.trim());
        u.setPrenom(prenom.trim());
        u.setEmail(normalizedEmail);
        u.setDateCreation(LocalDateTime.now());
        Utilisateur saved = utilisateurRepository.save(u);
        initPreferencesInDatabaseIfEmpty(uid);

        sendWelcomeEmailIfPossible(saved);
        return saved;
    }

    private void sendWelcomeEmailIfPossible(Utilisateur user) {
        if (mailjetEmailSender == null || emailTemplateService == null) {
            log.debug("[AUTH EMAIL] MailjetEmailSender non injecté (constructeur legacy), email de bienvenue ignoré.");
            return;
        }
        String toEmail = user.getEmail();
        if (!mailjetEmailSender.isValidRecipientEmail(toEmail)) {
            log.warn("[AUTH EMAIL] Inscription uid={} sans adresse email valide ('{}'), email de bienvenue ignoré.",
                    user.getId(), toEmail);
            return;
        }

        log.info("[AUTH EMAIL] Registration welcome email requested | uid={} | to={} | mailjetConfigured={}",
                user.getId(), toEmail, mailjetEmailSender.isConfigured());
        try {
            String subject = emailTemplateService.buildWelcomeSubject();
            String html = emailTemplateService.buildWelcomeHtmlEmail(user.getNomComplet(), frontendUrl);
            String text = emailTemplateService.buildWelcomePlainTextEmail(user.getNomComplet(), frontendUrl);
            MailjetEmailSender.MailjetSendResult result =
                    mailjetEmailSender.sendHtmlEmailDetailed(toEmail, subject, html, text);
            log.info("[AUTH EMAIL SENT] Welcome email accepté par Mailjet (id={}, status={}) pour uid={} <{}>",
                    result.messageId(), result.messageStatus(), user.getId(), toEmail);
        } catch (MailjetEmailSender.MailjetDeliveryException e) {
            log.error("[AUTH EMAIL FAILED] Welcome email échoué pour uid={} <{}> | errorType={} | httpStatus={} | detail={}",
                    user.getId(), toEmail, e.getErrorType(), e.getStatusCode(),
                    mailjetEmailSender.sanitizeErrorMessage(e));
        } catch (Exception e) {
            log.error("[AUTH EMAIL FAILED] Erreur inattendue lors de l'envoi welcome email pour uid={} <{}> : {}",
                    user.getId(), toEmail, mailjetEmailSender.sanitizeErrorMessage(e));
        }
    }

    /**
     * Sends a password-reset confirmation / assistance email through Mailjet when the email belongs
     * to a registered ClassLink profile (never acts as an open relay and never leaks account existence).
     *
     * @return true if Mailjet accepted the email, false if skipped (unknown account or cooldown)
     */
    public boolean requestPasswordReset(String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) {
            throw new IllegalArgumentException("L'adresse email est requise");
        }
        String normalizedEmail = rawEmail.trim().toLowerCase();
        if (mailjetEmailSender != null && !mailjetEmailSender.isValidRecipientEmail(normalizedEmail)) {
            throw new IllegalArgumentException("Adresse email invalide");
        }

        boolean configured = mailjetEmailSender != null && mailjetEmailSender.isConfigured();
        log.info("[PASSWORD RESET] Email requested | to={} | mailjetConfigured={}", normalizedEmail, configured);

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

        if (mailjetEmailSender == null) {
            log.error("[PASSWORD RESET FAILED] MailjetEmailSender non configuré pour <{}>.", normalizedEmail);
            return false;
        }

        Utilisateur user = userOpt.get();
        String recipientName = !user.getNomComplet().isBlank() ? user.getNomComplet() : "Utilisateur";
        String subject = emailTemplateService.buildPasswordResetSubject();
        String html = emailTemplateService.buildPasswordResetHtmlEmail(recipientName, frontendUrl);
        String text = emailTemplateService.buildPasswordResetPlainTextEmail(recipientName, frontendUrl);

        try {
            MailjetEmailSender.MailjetSendResult result =
                    mailjetEmailSender.sendHtmlEmailDetailed(normalizedEmail, subject, html, text);
            passwordResetCooldowns.put(normalizedEmail, now);
            log.info("[PASSWORD RESET SENT] Email accepté par Mailjet (id={}, httpStatus={}) pour <{}>",
                    result.messageId(), result.httpStatus(), normalizedEmail);
            return true;
        } catch (MailjetEmailSender.MailjetDeliveryException e) {
            log.error("[PASSWORD RESET FAILED] Échec Mailjet pour <{}> | errorType={} | httpStatus={} | detail={}",
                    normalizedEmail, e.getErrorType(), e.getStatusCode(),
                    mailjetEmailSender.sanitizeErrorMessage(e));
            return false;
        } catch (Exception e) {
            log.error("[PASSWORD RESET FAILED] Erreur inattendue pour <{}> : {}",
                    normalizedEmail, mailjetEmailSender.sanitizeErrorMessage(e));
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
            if (u.getEmail() == null || u.getEmail().isBlank()) {
                u.setEmail(tokenEmail.trim().toLowerCase());
                return Optional.of(utilisateurRepository.save(u));
            }
        }
        return opt;
    }
}
