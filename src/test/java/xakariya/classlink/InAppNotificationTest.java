package xakariya.classlink;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xakariya.classlink.domain.enums.RoleClasse;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.Classe;
import xakariya.classlink.domain.model.Inscription;
import xakariya.classlink.domain.model.Notification;
import xakariya.classlink.domain.model.PreferenceNotification;
import xakariya.classlink.domain.model.Utilisateur;
import xakariya.classlink.repository.*;
import xakariya.classlink.service.AuthService;
import xakariya.classlink.service.NotificationService;
import xakariya.classlink.service.PublicationService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies in-app notifications, preferences, read tracking, and Google-auth profile persistence
 * after removing all email-sending channels.
 */
class InAppNotificationTest {

    private NotificationRepository notificationRepository;
    private PreferenceNotificationRepository preferenceRepository;
    private UtilisateurRepository utilisateurRepository;
    private InscriptionRepository inscriptionRepository;
    private ClasseRepository classeRepository;
    private PublicationRepository publicationRepository;
    private NotificationService notificationService;

    @BeforeEach
    void setUp() {
        DocumentStore store = new TestSupport().documentStore();
        notificationRepository = new NotificationRepositoryImpl(store);
        preferenceRepository = new PreferenceNotificationRepositoryImpl(store);
        utilisateurRepository = new UtilisateurRepositoryImpl(store);
        inscriptionRepository = new InscriptionRepositoryImpl(store);
        classeRepository = new ClasseRepositoryImpl(store);
        publicationRepository = new PublicationRepositoryImpl(store);
        notificationService = new NotificationService(notificationRepository, preferenceRepository);
    }

    @Test
    void createsInAppNotificationsAndTracksReadState() {
        Notification saved = notificationService.envoyerNotification(
                "student-1",
                "class-1",
                "Algorithmique",
                TypeNotification.NOUVEAU_DEVOIR,
                "Nouveau devoir : TP1",
                "À rendre vendredi.",
                "/classes/class-1?tab=WORK"
        );

        assertNotNull(saved);
        assertNotNull(saved.getId());
        assertEquals("student-1", saved.getUtilisateurId());
        assertEquals("Algorithmique", saved.getNomClasse());
        assertNull(saved.getDateLecture());

        assertEquals(1, notificationService.consulterNotifications("student-1").size());
        assertEquals(1, notificationService.consulterNotificationsNonLues("student-1").size());

        // Another user cannot mark student-1's notification as read
        notificationService.marquerCommeLu(saved.getId(), "other-user");
        assertEquals(1, notificationService.consulterNotificationsNonLues("student-1").size());

        // Owner marks notification as read
        notificationService.marquerCommeLu(saved.getId(), "student-1");
        assertEquals(0, notificationService.consulterNotificationsNonLues("student-1").size());

        // Bulk mark all read
        notificationService.envoyerNotification(
                "student-1", "class-1", "Algorithmique", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce 2", "Contenu", "/classes/class-1"
        );
        assertEquals(1, notificationService.consulterNotificationsNonLues("student-1").size());
        notificationService.marquerToutesCommeLues("student-1");
        assertEquals(0, notificationService.consulterNotificationsNonLues("student-1").size());
    }

    @Test
    void respectsDansApplicationPreferenceAndClassMuteSettings() {
        PreferenceNotification disabledPref = new PreferenceNotification(
                null, "student-muted", TypeNotification.NOUVEAU_COURS, false
        );
        preferenceRepository.save(disabledPref);

        Notification skipped = notificationService.envoyerNotification(
                "student-muted", "class-1", "Java", TypeNotification.NOUVEAU_COURS,
                "Cours 1", "Support", "/classes/class-1"
        );
        assertNull(skipped);
        assertTrue(notificationService.consulterNotifications("student-muted").isEmpty());

        // PublicationService notifies active members and skips class-muted members
        AuthService authService = new AuthService(utilisateurRepository, preferenceRepository);
        Utilisateur teacher = authService.inscrire("t-1", "Durand", "Alice", "alice@gmail.com");
        Utilisateur activeStudent = authService.inscrire("s-active", "Martin", "Bob", "bob@gmail.com");
        Utilisateur mutedStudent = authService.inscrire("s-muted", "Petit", "Lea", "lea@gmail.com");

        assertEquals("alice@gmail.com", teacher.getEmail());

        Classe cls = new Classe();
        cls.setId("cls-1");
        cls.setNom("Architecture");
        cls.setMatiere("Info");
        cls = classeRepository.save(cls);

        saveEnrollment(teacher, cls.getId(), RoleClasse.ENSEIGNANT, true);
        saveEnrollment(activeStudent, cls.getId(), RoleClasse.ETUDIANT, true);
        saveEnrollment(mutedStudent, cls.getId(), RoleClasse.ETUDIANT, false);

        PublicationService publicationService = new PublicationService(
                publicationRepository, classeRepository, inscriptionRepository, utilisateurRepository, notificationService
        );
        publicationService.publierAnnonce(
                cls.getId(), teacher.getId(), "Bienvenue", "Premier message", null
        );

        List<Notification> activeNotifs = notificationService.consulterNotifications(activeStudent.getId());
        assertEquals(1, activeNotifs.size());
        assertEquals("Architecture", activeNotifs.get(0).getNomClasse());
        assertTrue(notificationService.consulterNotifications(mutedStudent.getId()).isEmpty());
    }

    private void saveEnrollment(Utilisateur user, String classId, RoleClasse role, boolean notificationsActives) {
        Inscription ins = new Inscription();
        ins.setUtilisateurId(user.getId());
        ins.setClasseId(classId);
        ins.setRole(role);
        ins.setNomUtilisateur(user.getNom());
        ins.setPrenomUtilisateur(user.getPrenom());
        ins.setEmailUtilisateur(user.getEmail());
        ins.setNotificationsActives(notificationsActives);
        inscriptionRepository.save(ins);
    }
}
