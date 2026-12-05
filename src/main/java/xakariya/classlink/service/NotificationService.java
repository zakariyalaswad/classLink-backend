package xakariya.classlink.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.Notification;
import xakariya.classlink.domain.model.PreferenceNotification;
import xakariya.classlink.repository.NotificationRepository;
import xakariya.classlink.repository.PreferenceNotificationRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository notificationRepository;
    private final PreferenceNotificationRepository preferenceRepository;

    public NotificationService(NotificationRepository notificationRepository,
                               PreferenceNotificationRepository preferenceRepository) {
        this.notificationRepository = notificationRepository;
        this.preferenceRepository = preferenceRepository;
    }

    /**
     * Creates and persists an in-app notification in Firebase Realtime Database when enabled
     * by the recipient's notification preferences.
     */
    public Notification envoyerNotification(String utilisateurId, String classeId, String nomClasse,
                                            TypeNotification type, String titre, String message, String lienCible) {
        if (utilisateurId == null || utilisateurId.isBlank()) {
            log.warn("[NOTIFICATION SKIPPED] utilisateurId manquant ou vide pour notification type={} titre={}", type, titre);
            return null;
        }

        Optional<PreferenceNotification> prefOpt = preferenceRepository.findByUtilisateurIdAndType(utilisateurId, type);
        boolean dansApplication = prefOpt.map(p -> !Boolean.FALSE.equals(p.getDansApplication())).orElse(true);

        if (!dansApplication) {
            log.info("[NOTIFICATION SKIPPED] Préférence in-app désactivée pour uid={} | type={}", utilisateurId, type);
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

        return notificationRepository.save(notif);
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
}
