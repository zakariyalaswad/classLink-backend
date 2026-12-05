package xakariya.classlink.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import xakariya.classlink.domain.enums.EmailStatus;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.Notification;
import xakariya.classlink.domain.model.PreferenceNotification;
import xakariya.classlink.repository.NotificationRepository;
import xakariya.classlink.repository.PreferenceNotificationRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository notificationRepository;
    private final PreferenceNotificationRepository preferenceRepository;
    private final UserEmailResolver userEmailResolver;
    private final EmailTemplateService emailTemplateService;
    private final GoogleAppsScriptEmailSender emailSender;
    private final String frontendUrl;
    private final int maxEmailRetries;
    private final String emailTestTo;

    /** Guards against concurrent email sends for the same notification ID. */
    private final Set<String> inFlightNotificationIds = ConcurrentHashMap.newKeySet();

    @Autowired
    public NotificationService(NotificationRepository notificationRepository,
                               PreferenceNotificationRepository preferenceRepository,
                               UserEmailResolver userEmailResolver,
                               EmailTemplateService emailTemplateService,
                               GoogleAppsScriptEmailSender emailSender,
                               @Value("${app.frontend-url:http://localhost:4200}") String frontendUrl,
                               @Value("${app.email.max-retries:2}") int maxEmailRetries,
                               @Value("${app.email.test-to:}") String emailTestTo) {
        this.notificationRepository = notificationRepository;
        this.preferenceRepository = preferenceRepository;
        this.userEmailResolver = userEmailResolver;
        this.emailTemplateService = emailTemplateService;
        this.emailSender = emailSender;
        this.frontendUrl = frontendUrl != null ? frontendUrl.trim() : "http://localhost:4200";
        this.maxEmailRetries = Math.max(1, maxEmailRetries);
        this.emailTestTo = emailTestTo != null ? emailTestTo.trim() : "";

        log.info("[NOTIFICATION SERVICE INIT] frontendUrl={} | maxEmailRetries={} | emailTestToConfigured={} | googleScriptConfigured={}",
                this.frontendUrl, this.maxEmailRetries, !this.emailTestTo.isEmpty(), emailSender.isConfigured());
    }

    public NotificationService(NotificationRepository notificationRepository,
                               PreferenceNotificationRepository preferenceRepository,
                               UserEmailResolver userEmailResolver,
                               EmailTemplateService emailTemplateService,
                               GoogleAppsScriptEmailSender emailSender,
                               String frontendUrl,
                               int maxEmailRetries) {
        this(notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, emailSender, frontendUrl, maxEmailRetries, "");
    }

    /**
     * Dispatches an in-app notification and automatically sends an email to the recipient via Google Apps Script + Gmail.
     * In-app notifications are persisted in Firebase Realtime Database first and are always
     * preserved even if email delivery fails.
     */
    public Notification envoyerNotification(String utilisateurId, String classeId, String nomClasse,
                                            TypeNotification type, String titre, String message, String lienCible) {
        if (utilisateurId == null || utilisateurId.isBlank()) {
            log.warn("[NOTIFICATION SKIPPED] utilisateurId manquant ou vide pour notification type={} titre={}", type, titre);
            return null;
        }

        Optional<PreferenceNotification> prefOpt = preferenceRepository.findByUtilisateurIdAndType(utilisateurId, type);
        boolean dansApplication = prefOpt.map(p -> !Boolean.FALSE.equals(p.getDansApplication())).orElse(true);
        boolean parEmail = prefOpt.map(p -> !Boolean.FALSE.equals(p.getParEmail())).orElse(true);

        log.info("[NOTIFICATION REQUESTED] uid={} | type={} | classeId={} | dansApp={} | parEmail={}",
                utilisateurId, type, classeId, dansApplication, parEmail);

        if (!dansApplication && !parEmail) {
            log.info("[NOTIFICATION SKIPPED] Préférences utilisateur désactivées (in-app et email) pour uid={} | type={}",
                    utilisateurId, type);
            return null;
        }

        Notification notif = new Notification();
        notif.setUtilisateurId(utilisateurId);
        notif.setClasseId(classeId);
        notif.setNomClasse(nomClasse != null ? nomClasse : "");
        notif.setType(type);
        notif.setTitre(titre);
        notif.setMessage(message);
        notif.setLienCible(lienCible);
        notif.setDateCreation(LocalDateTime.now());
        notif.setEmailStatus(EmailStatus.PENDING);
        notif.setEmailAttempts(0);

        // 1. Always save the in-app notification in Firebase first
        Notification saved = notificationRepository.save(notif);

        // 2. Automatically trigger email delivery when enabled
        if (parEmail) {
            deliverEmailForNotification(saved.getId());
        } else {
            log.info("[EMAIL SKIPPED] Préférence email désactivée pour notification [{}] | uid={} | type={}",
                    saved.getId(), utilisateurId, type);
        }

        return notificationRepository.findById(saved.getId()).orElse(saved);
    }

    /**
     * Delivers (or retries delivering) the email for an existing notification without creating
     * a duplicate in-app notification or sending duplicate emails if already SENT.
     */
    public Notification deliverEmailForNotification(String notificationId) {
        if (notificationId == null || notificationId.isBlank()) {
            log.warn("[EMAIL SKIPPED] deliverEmailForNotification appelé avec notificationId vide");
            return null;
        }

        Optional<Notification> notifOpt = notificationRepository.findById(notificationId);
        if (notifOpt.isEmpty()) {
            log.warn("[EMAIL SKIPPED] Notification [{}] introuvable en base.", notificationId);
            return null;
        }

        Notification notif = notifOpt.get();
        if (notif.getEmailStatus() == EmailStatus.SENT) {
            log.info("[EMAIL SKIPPED] Email déjà SENT pour notification [{}], envoi dupliqué ignoré.", notificationId);
            return notif;
        }

        if (!inFlightNotificationIds.add(notificationId)) {
            log.info("[EMAIL SKIPPED] Livraison déjà en cours pour notification [{}].", notificationId);
            return notif;
        }

        try {
            // Re-check persisted state inside guard
            notif = notificationRepository.findById(notificationId).orElse(notif);
            if (notif.getEmailStatus() == EmailStatus.SENT) {
                log.info("[EMAIL SKIPPED] Notification [{}] déjà marquée SENT.", notificationId);
                return notif;
            }

            log.info("[EMAIL DELIVERY START] notificationId={} | uid={} | googleScriptConfigured={}",
                    notificationId, notif.getUtilisateurId(), emailSender.isConfigured());

            int priorAttempts = notif.getEmailAttempts() != null ? notif.getEmailAttempts() : 0;

            Optional<String> emailOpt = userEmailResolver.resolveEmailByUid(notif.getUtilisateurId());
            if (emailOpt.isEmpty()) {
                notif.setEmailAttempts(priorAttempts + 1);
                notif.setEmailStatus(EmailStatus.FAILED);
                notif.setEmailError("Adresse email du destinataire introuvable ou invalide pour UID " + notif.getUtilisateurId());
                Notification updated = notificationRepository.save(notif);
                log.warn("[EMAIL FAILED] Notification [{}] : destinataire UID [{}] sans adresse email valide.",
                        notificationId, notif.getUtilisateurId());
                return updated;
            }

            String toEmail = emailOpt.get();
            notif.setDestinataireEmail(toEmail);
            log.info("[EMAIL RECIPIENT VALIDATED] notificationId={} | to={}", notificationId, toEmail);

            String recipientName = userEmailResolver.resolveDisplayNameByUid(notif.getUtilisateurId());
            String subject = emailTemplateService.buildSubject(notif);
            String htmlBody = emailTemplateService.buildHtmlEmail(notif, recipientName, frontendUrl);

            Exception lastError = null;
            int attemptsMade = priorAttempts;

            for (int attempt = 1; attempt <= maxEmailRetries; attempt++) {
                attemptsMade = priorAttempts + attempt;
                log.info("[EMAIL ATTEMPT] notificationId={} | attempt={}/{} (totalAttempt={}) | to={}",
                        notificationId, attempt, maxEmailRetries, attemptsMade, toEmail);
                try {
                    GoogleAppsScriptEmailSender.EmailSendResult result =
                            emailSender.sendHtmlEmailDetailed(toEmail, subject, htmlBody);
                    if (!result.success()) {
                        throw new GoogleAppsScriptEmailSender.EmailDeliveryException(
                                result.requestId(),
                                "Google Apps Script n'a pas confirmé success=true",
                                result.httpStatus(),
                                false,
                                GoogleAppsScriptEmailSender.EmailErrorType.SCRIPT_EXECUTION_ERROR
                        );
                    }
                    notif.setEmailAttempts(attemptsMade);
                    notif.setEmailStatus(EmailStatus.SENT);
                    notif.setEmailSentAt(LocalDateTime.now());
                    notif.setEmailError(null);
                    Notification sentNotif = notificationRepository.save(notif);
                    log.info("[EMAIL SENT] Notification [{}] envoyée via Google Apps Script (requestId={}, httpStatus={}, message={}) à <{}> (tentative {})",
                            notificationId, result.requestId(), result.httpStatus(), result.providerMessage(), toEmail, attemptsMade);
                    return sentNotif;
                } catch (Exception e) {
                    lastError = e;
                    String errType = (e instanceof GoogleAppsScriptEmailSender.EmailDeliveryException ede)
                            ? ede.getErrorType().name()
                            : e.getClass().getSimpleName();
                    boolean retryable = (e instanceof GoogleAppsScriptEmailSender.EmailDeliveryException ede) && ede.isRetryable();
                    String sanitized = emailSender.sanitizeErrorMessage(e);

                    if (!retryable || attempt == maxEmailRetries) {
                        log.error("[EMAIL ATTEMPT FAILED] notificationId={} | attempt={}/{} | errorType={} | retryable={} | to={} | detail={}",
                                notificationId, attempt, maxEmailRetries, errType, retryable, toEmail, sanitized);
                    } else {
                        log.warn("[EMAIL ATTEMPT RETRY] notificationId={} | attempt={}/{} | errorType={} | to={} | detail={}",
                                notificationId, attempt, maxEmailRetries, errType, toEmail, sanitized);
                    }

                    // Do not waste retry attempts on non-retryable configuration/auth/validation errors or ambiguous timeouts
                    if (e instanceof GoogleAppsScriptEmailSender.EmailDeliveryException ede && !ede.isRetryable()) {
                        break;
                    }
                    if (e instanceof IllegalStateException) {
                        break;
                    }
                }
            }

            String sanitizedError = emailSender.sanitizeErrorMessage(lastError);
            notif.setEmailAttempts(attemptsMade);
            notif.setEmailStatus(EmailStatus.FAILED);
            notif.setEmailError(sanitizedError);
            Notification failedNotif = notificationRepository.save(notif);
            log.warn("[EMAIL FAILED] Notification [{}] vers <{}> après {} tentative(s) : {}",
                    notificationId, toEmail, attemptsMade, sanitizedError);
            return failedNotif;
        } finally {
            inFlightNotificationIds.remove(notificationId);
        }
    }

    /**
     * Retries sending an email for a failed notification belonging to the given user.
     */
    public Notification retryFailedEmail(String notificationId, String userId) {
        Notification notif = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new IllegalArgumentException("Notification introuvable: " + notificationId));
        if (!userId.equals(notif.getUtilisateurId())) {
            throw new SecurityException("Accès refusé à cette notification");
        }
        log.info("[EMAIL RETRY REQUESTED] notificationId={} | uid={}", notificationId, userId);
        return deliverEmailForNotification(notificationId);
    }

    public List<Notification> consulterNotifications(String utilisateurId) {
        return notificationRepository.findByUtilisateurId(utilisateurId);
    }

    public List<Notification> consulterNotificationsNonLues(String utilisateurId) {
        return notificationRepository.findByUtilisateurIdAndDateLectureIsNull(utilisateurId);
    }

    public void marquerCommeLu(String notificationId, String utilisateurId) {
        notificationRepository.findById(notificationId)
                .filter(n -> utilisateurId.equals(n.getUtilisateurId()))
                .ifPresent(n -> {
                    n.setDateLecture(LocalDateTime.now());
                    notificationRepository.save(n);
                });
    }

    public void marquerToutesCommeLues(String utilisateurId) {
        notificationRepository.markAllAsReadForUser(utilisateurId);
    }

    /**
     * Sends a single Google Apps Script + Gmail smoke-test email to EMAIL_TEST_TO (or the caller's resolved email)
     * without broadcasting to other registered users.
     */
    public Notification sendSmokeTestEmail(String callerUid, String configuredTestTo) {
        String targetEmail = (configuredTestTo != null && !configuredTestTo.isBlank())
                ? configuredTestTo.trim()
                : (!this.emailTestTo.isEmpty() ? this.emailTestTo : userEmailResolver.resolveEmailByUid(callerUid).orElse(""));

        log.info("[EMAIL SMOKE TEST REQUESTED] callerUid={} | to={} | googleScriptConfigured={}",
                callerUid, targetEmail.isEmpty() ? "<vide>" : targetEmail, emailSender.isConfigured());

        Notification probe = new Notification();
        probe.setUtilisateurId(callerUid);
        probe.setNomClasse("Vérification Google Apps Script");
        probe.setType(TypeNotification.NOUVELLE_ANNONCE);
        probe.setTitre("Test de livraison email ClassLink (Gmail)");
        probe.setMessage("Cet email confirme que l'envoi HTTPS via Google Apps Script + Gmail de ClassLink fonctionne.");
        probe.setLienCible("/notifications");
        probe.setDateCreation(LocalDateTime.now());
        probe.setDestinataireEmail(targetEmail);
        probe.setEmailAttempts(1);

        if (!userEmailResolver.isValidEmail(targetEmail)) {
            probe.setEmailStatus(EmailStatus.FAILED);
            probe.setEmailError("Destinataire EMAIL_TEST_TO manquant ou invalide");
            log.warn("[EMAIL SMOKE TEST FAILED] Destinataire EMAIL_TEST_TO manquant ou invalide (callerUid={})", callerUid);
            return probe;
        }

        String recipientName = userEmailResolver.resolveDisplayNameByUid(callerUid);
        String subject = emailTemplateService.buildSubject(probe);
        String htmlBody = emailTemplateService.buildHtmlEmail(probe, recipientName, frontendUrl);

        try {
            GoogleAppsScriptEmailSender.EmailSendResult result =
                    emailSender.sendHtmlEmailDetailed(targetEmail, subject, htmlBody);
            probe.setEmailStatus(EmailStatus.SENT);
            probe.setEmailSentAt(LocalDateTime.now());
            probe.setEmailError(null);
            log.info("[EMAIL SMOKE TEST SENT] Email accepté par Google Apps Script (requestId={}, httpStatus={}, message={}) pour <{}>",
                    result.requestId(), result.httpStatus(), result.providerMessage(), targetEmail);
        } catch (Exception e) {
            String sanitized = emailSender.sanitizeErrorMessage(e);
            String errorType = (e instanceof GoogleAppsScriptEmailSender.EmailDeliveryException ede)
                    ? ede.getErrorType().name()
                    : e.getClass().getSimpleName();
            probe.setEmailStatus(EmailStatus.FAILED);
            probe.setEmailError(sanitized);
            log.error("[EMAIL SMOKE TEST FAILED] errorType={} | to={} | detail={}", errorType, targetEmail, sanitized);
        }
        return probe;
    }
}
