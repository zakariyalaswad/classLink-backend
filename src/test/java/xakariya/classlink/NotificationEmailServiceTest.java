package xakariya.classlink;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import xakariya.classlink.domain.enums.EmailStatus;
import xakariya.classlink.domain.enums.RoleClasse;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.Classe;
import xakariya.classlink.domain.model.Inscription;
import xakariya.classlink.domain.model.Notification;
import xakariya.classlink.domain.model.PreferenceNotification;
import xakariya.classlink.domain.model.Utilisateur;
import xakariya.classlink.repository.*;
import xakariya.classlink.service.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit, mocked-HTTPS, and embedded-HTTP integration tests for ClassLink notifications
 * and Mailjet Send API v3.1 HTTPS delivery:
 * 1. Notification creation & DocumentStore persistence
 * 2. Recipient email resolution (Utilisateur DB, Inscription fallback, Firebase Auth UID provider)
 * 3. Successful HTTPS API delivery to https://api.mailjet.com/v3.1/send (port 443)
 * 4. Missing & invalid recipient email handling
 * 5. HTTP error handling: missing secret key, invalid API key (401/403), invalid sender (local + 400/200-error), rate limits (429), 5xx, network/timeout
 * 6. API key / Secret key / Basic token sanitization (never leaked in errors or logs)
 * 7. Duplicate-send protection & retry behavior without duplicate notifications
 * 8. Notification persistence when email delivery fails
 * 9. Smoke-test email delivery via Mailjet (MAIL_TEST_TO)
 * 10. Real Java HttpClient integration test against an embedded HTTP server
 */
class NotificationEmailServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private DocumentStore store;
    private NotificationRepository notificationRepository;
    private PreferenceNotificationRepository preferenceRepository;
    private UtilisateurRepository utilisateurRepository;
    private InscriptionRepository inscriptionRepository;
    private UserEmailResolver userEmailResolver;
    private EmailTemplateService emailTemplateService;

    @BeforeEach
    void setUp() {
        store = new TestSupport().documentStore();
        notificationRepository = new NotificationRepositoryImpl(store);
        preferenceRepository = new PreferenceNotificationRepositoryImpl(store);
        utilisateurRepository = new UtilisateurRepositoryImpl(store);
        inscriptionRepository = new InscriptionRepositoryImpl(store);
        userEmailResolver = new UserEmailResolver(utilisateurRepository, inscriptionRepository);
        emailTemplateService = new EmailTemplateService();
    }

    private Utilisateur saveUser(String uid, String prenom, String nom, String email) {
        Utilisateur u = new Utilisateur();
        u.setId(uid);
        u.setPrenom(prenom);
        u.setNom(nom);
        u.setEmail(email);
        return utilisateurRepository.save(u);
    }

    record CapturedRequest(URI uri, Map<String, String> headers, String jsonBody) {}

    /** Mocked HTTPS transport capturing every request sent to https://api.mailjet.com/v3.1/send. */
    static class MockMailjetHttpTransport implements MailjetEmailSender.HttpTransport {
        final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger callCount = new AtomicInteger(0);
        volatile MailjetEmailSender.HttpTransport delegate =
                (uri, headers, body) -> new MailjetEmailSender.HttpExchangeResult(
                        200,
                        "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"to@classlink.test\",\"MessageID\":123456789}]}]}"
                );

        @Override
        public MailjetEmailSender.HttpExchangeResult execute(URI uri, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException {
            callCount.incrementAndGet();
            requests.add(new CapturedRequest(uri, new LinkedHashMap<>(headers), jsonBody));
            return delegate.execute(uri, headers, jsonBody);
        }
    }

    private static String basicAuth(String apiKey, String secretKey) {
        return "Basic " + Base64.getEncoder().encodeToString((apiKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void enforcesHttpsEndpointForNonLoopbackHosts() {
        assertThrows(IllegalArgumentException.class, () ->
                new MailjetEmailSender("mj_test_api_key", "mj_test_secret_key", "noreply@classlink.test", "http://api.mailjet.com/v3.1/send", null)
        );
    }

    @Test
    void createsNotificationPersistsInStoreAndDeliversEmailOverHttpsToMailjetApi() throws Exception {
        saveUser("teacher-1", "Alice", "Durand", "alice.teacher@classlink.test");
        saveUser("student-1", "Bob", "Martin", "bob.student@classlink.test");

        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();
        MailjetEmailSender sender = new MailjetEmailSender(
                "mj_live_apiKey123",
                "mj_live_secretKey456",
                "noreply@classlink.edu",
                MailjetEmailSender.DEFAULT_MAILJET_API_URL,
                transport
        );
        NotificationService service = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "https://classlink.onrender.com", 2
        );

        Notification created = service.envoyerNotification(
                "student-1",
                "class-101",
                "Architecture Logicielle",
                TypeNotification.NOUVEAU_DEVOIR,
                "Nouveau devoir : TP Spring <script>alert(1)</script>",
                "Veuillez rendre le TP avant vendredi & vérifier vos tests.",
                "/classes/class-101?tab=WORK"
        );

        assertNotNull(created);
        assertNotNull(created.getId());
        Optional<Notification> fromDb = notificationRepository.findById(created.getId());
        assertTrue(fromDb.isPresent());

        assertEquals("student-1", fromDb.get().getUtilisateurId());
        assertEquals(EmailStatus.SENT, fromDb.get().getEmailStatus());
        assertEquals("bob.student@classlink.test", fromDb.get().getDestinataireEmail());
        assertEquals(1, fromDb.get().getEmailAttempts());
        assertNotNull(fromDb.get().getEmailSentAt());
        assertNull(fromDb.get().getEmailError());

        assertEquals(1, transport.requests.size());
        CapturedRequest req = transport.requests.get(0);
        assertEquals("https", req.uri().getScheme());
        assertEquals("api.mailjet.com", req.uri().getHost());
        assertEquals(-1, req.uri().getPort()); // Default HTTPS port 443
        assertEquals("/v3.1/send", req.uri().getPath());
        assertEquals(basicAuth("mj_live_apiKey123", "mj_live_secretKey456"), req.headers().get("Authorization"));
        assertEquals("application/json", req.headers().get("Content-Type"));

        JsonNode payload = mapper.readTree(req.jsonBody());
        JsonNode msg = payload.get("Messages").get(0);
        assertEquals("noreply@classlink.edu", msg.get("From").get("Email").asText());
        assertEquals("ClassLink", msg.get("From").get("Name").asText());
        assertEquals("bob.student@classlink.test", msg.get("To").get(0).get("Email").asText());
        assertEquals("[ClassLink - Architecture Logicielle] Nouveau devoir : TP Spring <script>alert(1)</script>",
                msg.get("Subject").asText());

        String html = msg.get("HTMLPart").asText();
        String text = msg.get("TextPart").asText();
        assertTrue(html.contains("ClassLink"));
        assertTrue(html.contains("Bob Martin"));
        assertTrue(html.contains("Architecture Logicielle"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("https://classlink.onrender.com/classes/class-101?tab=WORK"));
        assertTrue(text.contains("https://classlink.onrender.com/classes/class-101?tab=WORK"));
    }

    @Test
    void resolvesRecipientEmailViaInscriptionAndFirebaseAuthFallback() {
        saveUser("uid-ins", "Claire", "Petit", "");
        Inscription ins = new Inscription();
        ins.setUtilisateurId("uid-ins");
        ins.setClasseId("c1");
        ins.setRole(RoleClasse.ETUDIANT);
        ins.setEmailUtilisateur("claire.petit@univ.fr");
        inscriptionRepository.save(ins);

        Optional<String> fromIns = userEmailResolver.resolveEmailByUid("uid-ins");
        assertTrue(fromIns.isPresent());
        assertEquals("claire.petit@univ.fr", fromIns.get());
        assertEquals("claire.petit@univ.fr", utilisateurRepository.findById("uid-ins").orElseThrow().getEmail());

        saveUser("uid-fb-auth", "David", "Moreau", null);
        userEmailResolver.setFirebaseAuthEmailProvider(uid ->
                "uid-fb-auth".equals(uid) ? Optional.of("david.moreau@firebase.test") : Optional.empty()
        );

        Optional<String> fromFbAuth = userEmailResolver.resolveEmailByUid("uid-fb-auth");
        assertTrue(fromFbAuth.isPresent());
        assertEquals("david.moreau@firebase.test", fromFbAuth.get());
        assertEquals("david.moreau@firebase.test", utilisateurRepository.findById("uid-fb-auth").orElseThrow().getEmail());
    }

    @Test
    void handlesMissingAndInvalidRecipientEmailWhilePreservingInAppNotification() {
        saveUser("uid-no-email", "Sans", "Email", "");
        saveUser("uid-bad-email", "Bad", "Email", "not-an-email@@bad..com");

        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();
        MailjetEmailSender sender = new MailjetEmailSender(
                "mj_test_api123", "mj_test_sec456", "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        NotificationService service = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "http://localhost:4200", 2
        );

        Notification n1 = service.envoyerNotification(
                "uid-no-email", "c1", "Maths", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce 1", "Contenu 1", "/classes/c1"
        );
        assertNotNull(n1);
        assertEquals(EmailStatus.FAILED, n1.getEmailStatus());
        assertNotNull(n1.getEmailError());
        assertEquals(1, notificationRepository.findByUtilisateurId("uid-no-email").size());

        Notification n2 = service.envoyerNotification(
                "uid-bad-email", "c1", "Maths", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce 2", "Contenu 2", "/classes/c1"
        );
        assertNotNull(n2);
        assertEquals(EmailStatus.FAILED, n2.getEmailStatus());
        assertEquals(1, notificationRepository.findByUtilisateurId("uid-bad-email").size());
        assertEquals(0, transport.callCount.get());
    }

    @Test
    void handlesInvalidApiKeyMissingSecretInvalidSenderRateLimitsAndMasksSecrets() {
        saveUser("student-err", "Sara", "Benali", "sara@classlink.test");

        String secretApiKey = "mj_SuperSecretApiKey987654";
        String secretKey = "mj_SuperSecretPrivateKey321";
        String basicToken = Base64.getEncoder().encodeToString((secretApiKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();

        // A. Invalid credentials (HTTP 401) echoing key/secret/token -> non-retryable + masked
        transport.delegate = (uri, headers, body) -> new MailjetEmailSender.HttpExchangeResult(
                401,
                "{\"ErrorCode\":\"MJ-401\",\"ErrorMessage\":\"Invalid credentials " + secretApiKey + " / " + secretKey + " / Basic " + basicToken + "\"}"
        );
        MailjetEmailSender invalidKeySender = new MailjetEmailSender(
                secretApiKey, secretKey, "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        NotificationService serviceWithBadKey = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, invalidKeySender, "http://localhost:4200", 3
        );

        Notification authFailed = serviceWithBadKey.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce Sécurité", "Contenu", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, authFailed.getEmailStatus());
        assertEquals(1, authFailed.getEmailAttempts()); // Non-retryable 401 stops after 1 attempt
        assertFalse(authFailed.getEmailError().contains(secretApiKey));
        assertFalse(authFailed.getEmailError().contains(secretKey));
        assertFalse(authFailed.getEmailError().contains(basicToken));
        assertTrue(authFailed.getEmailError().contains("***"));
        assertFalse(invalidKeySender.toString().contains(secretApiKey));
        assertFalse(invalidKeySender.toString().contains(secretKey));

        // A2. Missing MAILJET_SECRET_KEY -> non-retryable, zero HTTP calls
        MockMailjetHttpTransport noSecretTransport = new MockMailjetHttpTransport();
        MailjetEmailSender missingSecretSender = new MailjetEmailSender(
                secretApiKey, "", "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, noSecretTransport
        );
        NotificationService serviceMissingSecret = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, missingSecretSender, "http://localhost:4200", 2
        );
        Notification missingSecretNotif = serviceMissingSecret.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce Secret", "Contenu", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, missingSecretNotif.getEmailStatus());
        assertEquals(0, noSecretTransport.callCount.get());
        assertTrue(missingSecretNotif.getEmailError().contains("MAILJET_SECRET_KEY"));

        // B. Invalid sender address (malformed MAIL_FROM) -> non-retryable, zero HTTP calls
        MockMailjetHttpTransport badFromTransport = new MockMailjetHttpTransport();
        MailjetEmailSender invalidFromSender = new MailjetEmailSender(
                secretApiKey, secretKey, "invalid-sender-format", MailjetEmailSender.DEFAULT_MAILJET_API_URL, badFromTransport
        );
        NotificationService serviceWithBadFrom = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, invalidFromSender, "http://localhost:4200", 2
        );
        Notification badFromNotif = serviceWithBadFrom.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVEAU_COURS,
                "Cours 1", "Support", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, badFromNotif.getEmailStatus());
        assertEquals(1, badFromNotif.getEmailAttempts());
        assertEquals(0, badFromTransport.callCount.get());
        assertTrue(badFromNotif.getEmailError().contains("MAIL_FROM"));

        // C. HTTP 400 unverified sender from Mailjet -> non-retryable, notification still persisted
        MockMailjetHttpTransport unverifiedDomainTransport = new MockMailjetHttpTransport();
        unverifiedDomainTransport.delegate = (uri, headers, body) -> new MailjetEmailSender.HttpExchangeResult(
                400,
                "{\"Messages\":[{\"Status\":\"error\",\"Errors\":[{\"ErrorCode\":\"send-0008\",\"ErrorMessage\":\"Sender email address is not validated.\"}]}]}"
        );
        MailjetEmailSender unverifiedSender = new MailjetEmailSender(
                secretApiKey, secretKey, "sender@gmail.com", MailjetEmailSender.DEFAULT_MAILJET_API_URL, unverifiedDomainTransport
        );
        NotificationService serviceUnverified = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, unverifiedSender, "http://localhost:4200", 2
        );
        Notification domainFailed = serviceUnverified.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVEAU_COURS,
                "Cours 2", "Support", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, domainFailed.getEmailStatus());
        assertEquals(1, domainFailed.getEmailAttempts());
        assertTrue(domainFailed.getEmailError().contains("400"));
        assertTrue(domainFailed.getEmailError().contains("send-0008"));

        // C2. HTTP 200 with per-message Status=error -> non-retryable FAILED
        MockMailjetHttpTransport messageErrorTransport = new MockMailjetHttpTransport();
        messageErrorTransport.delegate = (uri, headers, body) -> new MailjetEmailSender.HttpExchangeResult(
                200,
                "{\"Messages\":[{\"Status\":\"error\",\"Errors\":[{\"ErrorCode\":\"MJ-001\",\"ErrorMessage\":\"Blocked recipient\"}]}]}"
        );
        MailjetEmailSender msgErrSender = new MailjetEmailSender(
                secretApiKey, secretKey, "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, messageErrorTransport
        );
        NotificationService msgErrService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, msgErrSender, "http://localhost:4200", 2
        );
        Notification msgErrNotif = msgErrService.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVEAU_COURS,
                "Cours 3", "Support", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, msgErrNotif.getEmailStatus());
        assertEquals(1, msgErrNotif.getEmailAttempts());
        assertTrue(msgErrNotif.getEmailError().contains("MJ-001"));

        // D. HTTP 429 rate limit on attempt 1 -> automatic retry succeeds on attempt 2!
        MockMailjetHttpTransport rateLimitTransport = new MockMailjetHttpTransport();
        AtomicInteger rlAttempt = new AtomicInteger(0);
        rateLimitTransport.delegate = (uri, headers, body) -> {
            if (rlAttempt.incrementAndGet() == 1) {
                return new MailjetEmailSender.HttpExchangeResult(
                        429,
                        "{\"ErrorCode\":\"MJ-429\",\"ErrorMessage\":\"Too many requests\"}"
                );
            }
            return new MailjetEmailSender.HttpExchangeResult(
                    200,
                    "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"sara@classlink.test\",\"MessageID\":999001}]}]}"
            );
        };
        MailjetEmailSender rlSender = new MailjetEmailSender(
                secretApiKey, secretKey, "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, rateLimitTransport
        );
        NotificationService rlService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, rlSender, "http://localhost:4200", 2
        );
        Notification recoveredFrom429 = rlService.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOTE_PUBLIEE,
                "Note", "19/20", "/classes/c1"
        );
        assertEquals(EmailStatus.SENT, recoveredFrom429.getEmailStatus());
        assertEquals(2, recoveredFrom429.getEmailAttempts());
        assertEquals(2, rateLimitTransport.callCount.get());

        // All 6 notifications remain persisted in the store
        assertEquals(6, notificationRepository.findByUtilisateurId("student-err").size());
    }

    @Test
    void handlesNetworkFailuresSupportsManualRetryAndPreventsDuplicateSends() {
        saveUser("student-retry", "Lucas", "Bernard", "lucas@classlink.test");

        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();
        transport.delegate = (uri, headers, body) -> {
            throw new HttpTimeoutException("HTTPS connection timed out");
        };

        MailjetEmailSender sender = new MailjetEmailSender(
                "mj_test_retryApi", "mj_test_retrySecret", "ClassLink <noreply@classlink.edu>", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        NotificationService service = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "http://localhost:4200", 2
        );

        Notification failed = service.envoyerNotification(
                "student-retry", "c1", "Physique", TypeNotification.NOTE_PUBLIEE,
                "Note publiée", "Votre note est 18/20", "/classes/c1?tab=GRADES"
        );

        assertNotNull(failed);
        assertEquals(EmailStatus.FAILED, failed.getEmailStatus());
        assertEquals(2, failed.getEmailAttempts()); // Retried maxEmailRetries (2) times
        assertEquals(2, transport.callCount.get());
        assertNotNull(failed.getEmailError());
        assertEquals(1, service.consulterNotifications("student-retry").size());

        // Authorization check: another user cannot retry this user's notification email
        assertThrows(SecurityException.class, () -> service.retryFailedEmail(failed.getId(), "other-user-uid"));

        // Network recovers (first ConnectException on attempt 1 of retry, then 200 OK on attempt 2!)
        AtomicInteger recoveryStep = new AtomicInteger(0);
        transport.delegate = (uri, headers, body) -> {
            if (recoveryStep.incrementAndGet() == 1) {
                throw new ConnectException("Transient network reset");
            }
            return new MailjetEmailSender.HttpExchangeResult(
                    200,
                    "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"lucas@classlink.test\",\"MessageID\":789001}]}]}"
            );
        };

        Notification retried = service.retryFailedEmail(failed.getId(), "student-retry");
        assertEquals(EmailStatus.SENT, retried.getEmailStatus());
        assertEquals(4, retried.getEmailAttempts()); // 2 prior + 2 during recovery
        assertNull(retried.getEmailError());
        assertNotNull(retried.getEmailSentAt());
        assertEquals(4, transport.callCount.get());
        assertEquals(1, service.consulterNotifications("student-retry").size());

        // Duplicate email prevention: calling deliverEmailForNotification or retryFailedEmail again does NOT send again
        service.deliverEmailForNotification(failed.getId());
        service.retryFailedEmail(failed.getId(), "student-retry");
        assertEquals(4, transport.callCount.get());
    }

    @Test
    void respectsDatabasePreferencesWhenUserDisablesEmailOrAppNotification() {
        saveUser("student-pref", "Emma", "Roux", "emma@classlink.test");
        preferenceRepository.save(new PreferenceNotification(
                null, "student-pref", TypeNotification.NOUVEAU_COMMENTAIRE, true, false
        ));

        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();
        MailjetEmailSender sender = new MailjetEmailSender(
                "mj_test_prefApi", "mj_test_prefSecret", "noreply@classlink.edu", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        NotificationService service = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "http://localhost:4200", 1
        );

        Notification created = service.envoyerNotification(
                "student-pref", "c1", "Chimie", TypeNotification.NOUVEAU_COMMENTAIRE,
                "Nouveau commentaire", "Bravo !", "/classes/c1"
        );

        assertNotNull(created);
        assertEquals(1, service.consulterNotifications("student-pref").size());
        assertEquals(0, transport.callCount.get());
    }

    @Test
    void deliversRealHttpRequestUsingJavaHttpClientAndSmokeTestEndpoint() throws Exception {
        saveUser("student-http", "Nadia", "Khelifi", "nadia@classlink.test");

        AtomicReference<String> capturedAuthHeader = new AtomicReference<>();
        AtomicReference<String> capturedContentType = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicInteger serverHits = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v3.1/send", exchange -> {
            serverHits.incrementAndGet();
            capturedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            capturedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            byte[] resp = "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"nadia@classlink.test\",\"MessageID\":420001}]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String localApiUrl = "http://127.0.0.1:" + port + "/v3.1/send";

            MailjetEmailSender realHttpSender = new MailjetEmailSender(
                    "mj_integration_api",
                    "mj_integration_secret",
                    "ClassLink <zakariyalaswad@gmail.com>",
                    localApiUrl
            );
            NotificationService service = new NotificationService(
                    notificationRepository, preferenceRepository, userEmailResolver,
                    emailTemplateService, realHttpSender, "https://classlink-app.example.com", 1, "qa@classlink.test"
            );

            // 1. Standard notification email over real HTTP socket
            Notification sent = service.envoyerNotification(
                    "student-http", "class-42", "Informatique", TypeNotification.NOUVELLE_ANNONCE,
                    "Bienvenue en Informatique", "Le cours commence lundi à 9h.", "/classes/class-42"
            );

            assertEquals(EmailStatus.SENT, sent.getEmailStatus());
            assertEquals("nadia@classlink.test", sent.getDestinataireEmail());
            assertEquals(1, serverHits.get());
            assertEquals(basicAuth("mj_integration_api", "mj_integration_secret"), capturedAuthHeader.get());
            assertEquals("application/json", capturedContentType.get());

            JsonNode firstMsg = mapper.readTree(capturedBody.get()).get("Messages").get(0);
            assertEquals("zakariyalaswad@gmail.com", firstMsg.get("From").get("Email").asText());
            assertEquals("ClassLink", firstMsg.get("From").get("Name").asText());
            assertEquals("nadia@classlink.test", firstMsg.get("To").get(0).get("Email").asText());
            assertTrue(firstMsg.get("HTMLPart").asText().contains("Bienvenue en Informatique"));

            // 2. Smoke-test email (MAIL_TEST_TO) over real HTTP socket
            Notification smoke = service.sendSmokeTestEmail("student-http", "");
            assertEquals(EmailStatus.SENT, smoke.getEmailStatus());
            assertEquals("qa@classlink.test", smoke.getDestinataireEmail());
            assertEquals(2, serverHits.get());

            JsonNode smokeMsg = mapper.readTree(capturedBody.get()).get("Messages").get(0);
            assertEquals("qa@classlink.test", smokeMsg.get("To").get(0).get("Email").asText());
            assertTrue(smokeMsg.get("Subject").asText().contains("Mailjet"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void distinguishesHttpErrorTypesTimeoutsMessageLevelErrorsMissingConfigAndQuotedSender() {
        String apiKey = "mj_key_secret_abc";
        String secretKey = "mj_priv_secret_xyz";
        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();

        // Quoted MAIL_FROM from Render env var is normalized cleanly
        MailjetEmailSender quotedSender = new MailjetEmailSender(
                apiKey, secretKey, "\"ClassLink\" <zakariyalaswad@gmail.com>",
                MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        assertTrue(quotedSender.isConfigured());
        MailjetEmailSender.SenderIdentity identity = quotedSender.resolveSenderIdentity();
        assertEquals("zakariyalaswad@gmail.com", identity.email());
        assertEquals("ClassLink", identity.name());

        // Missing MAILJET_API_KEY
        MailjetEmailSender missingApiKey = new MailjetEmailSender(
                "", secretKey, "zakariyalaswad@gmail.com", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        MailjetEmailSender.MailjetDeliveryException exMissingKey = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> missingApiKey.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.MISSING_CONFIGURATION, exMissingKey.getErrorType());

        // Missing MAIL_FROM
        MailjetEmailSender missingFrom = new MailjetEmailSender(
                apiKey, secretKey, "", MailjetEmailSender.DEFAULT_MAILJET_API_URL, transport
        );
        MailjetEmailSender.MailjetDeliveryException exMissingFrom = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> missingFrom.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.MISSING_CONFIGURATION, exMissingFrom.getErrorType());

        // Invalid recipient
        MailjetEmailSender.MailjetDeliveryException exBadRecipient = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("not-an-email", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.INVALID_RECIPIENT, exBadRecipient.getErrorType());

        // HTTP 401 vs HTTP 403
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(401, "{\"ErrorMessage\":\"Unauthorized\"}");
        MailjetEmailSender.MailjetDeliveryException ex401 = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.HTTP_401_UNAUTHORIZED, ex401.getErrorType());
        assertFalse(ex401.isRetryable());

        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(403, "{\"ErrorMessage\":\"Forbidden\"}");
        MailjetEmailSender.MailjetDeliveryException ex403 = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.HTTP_403_FORBIDDEN, ex403.getErrorType());
        assertFalse(ex403.isRetryable());

        // HTTP 503 Server Error -> retryable HTTP_5XX_SERVER_ERROR
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(503, "Service Unavailable");
        MailjetEmailSender.MailjetDeliveryException ex503 = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.HTTP_5XX_SERVER_ERROR, ex503.getErrorType());
        assertTrue(ex503.isRetryable());

        // Network timeout -> retryable NETWORK_TIMEOUT
        transport.delegate = (uri, h, b) -> { throw new HttpTimeoutException("Timed out"); };
        MailjetEmailSender.MailjetDeliveryException exTimeout = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.NETWORK_TIMEOUT, exTimeout.getErrorType());
        assertTrue(exTimeout.isRetryable());

        // HTTP 200 with empty or malformed JSON -> MESSAGE_LEVEL_ERROR (not silently treated as success)
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(200, "");
        MailjetEmailSender.MailjetDeliveryException exEmpty200 = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.MESSAGE_LEVEL_ERROR, exEmpty200.getErrorType());

        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(200, "not-json");
        MailjetEmailSender.MailjetDeliveryException exMalformed200 = assertThrows(
                MailjetEmailSender.MailjetDeliveryException.class,
                () -> quotedSender.sendHtmlEmailDetailed("user@classlink.test", "Subj", "<p>Hi</p>", "Hi")
        );
        assertEquals(MailjetEmailSender.MailjetErrorType.MESSAGE_LEVEL_ERROR, exMalformed200.getErrorType());

        // HTTP 200 with valid MessageID & MessageUUID
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(
                200,
                "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"user@classlink.test\",\"MessageID\":555123,\"MessageUUID\":\"uuid-555\"}]}]}"
        );
        MailjetEmailSender.MailjetSendResult ok = quotedSender.sendHtmlEmailDetailed(
                "user@classlink.test", "Subj", "<p>Hi</p>", "Hi"
        );
        assertEquals(200, ok.httpStatus());
        assertEquals("success", ok.messageStatus());
        assertEquals("555123", ok.messageId());
        assertEquals("uuid-555", ok.messageUuid());
    }

    @Test
    void invokesEmailSenderOnRegistrationForgotPasswordAndPublicationNotifications() throws Exception {
        MockMailjetHttpTransport transport = new MockMailjetHttpTransport();
        MailjetEmailSender sender = new MailjetEmailSender(
                "mj_reg_key",
                "mj_reg_secret",
                "ClassLink <zakariyalaswad@gmail.com>",
                MailjetEmailSender.DEFAULT_MAILJET_API_URL,
                transport
        );
        AuthService authService = new AuthService(
                utilisateurRepository,
                preferenceRepository,
                sender,
                emailTemplateService,
                "https://classlink-ftd.onrender.com"
        );

        // 1. Registration triggers Mailjet welcome email once (idempotent on duplicate call)
        Utilisateur registered = authService.inscrire("uid-new", "Laswad", "Zakariya", "zak.student@classlink.test");
        assertNotNull(registered);
        assertEquals(1, transport.callCount.get());
        JsonNode welcomeMsg = mapper.readTree(transport.requests.get(0).jsonBody()).get("Messages").get(0);
        assertEquals("zakariyalaswad@gmail.com", welcomeMsg.get("From").get("Email").asText());
        assertEquals("zak.student@classlink.test", welcomeMsg.get("To").get(0).get("Email").asText());
        assertTrue(welcomeMsg.get("Subject").asText().contains("Bienvenue"));
        assertEquals(basicAuth("mj_reg_key", "mj_reg_secret"), transport.requests.get(0).headers().get("Authorization"));

        // Duplicate inscrire call does not resend welcome email
        authService.inscrire("uid-new", "Laswad", "Zakariya", "zak.student@classlink.test");
        assertEquals(1, transport.callCount.get());

        // Registration still succeeds if Mailjet fails
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(401, "{\"ErrorMessage\":\"Bad key\"}");
        Utilisateur fallbackUser = authService.inscrire("uid-fail-mail", "Test", "User", "failmail@classlink.test");
        assertNotNull(fallbackUser);
        assertTrue(utilisateurRepository.findById("uid-fail-mail").isPresent());
        assertEquals(2, transport.callCount.get());

        // 2. Forgot password sends email for registered user, skips unknown email, and throttles repeats
        transport.delegate = (uri, h, b) -> new MailjetEmailSender.HttpExchangeResult(
                200,
                "{\"Messages\":[{\"Status\":\"success\",\"To\":[{\"Email\":\"zak.student@classlink.test\",\"MessageID\":777888}]}]}"
        );
        assertFalse(authService.requestPasswordReset("unknown@classlink.test"));
        assertEquals(2, transport.callCount.get());

        assertTrue(authService.requestPasswordReset("zak.student@classlink.test"));
        assertEquals(3, transport.callCount.get());
        JsonNode resetMsg = mapper.readTree(transport.requests.get(2).jsonBody()).get("Messages").get(0);
        assertTrue(resetMsg.get("Subject").asText().contains("mot de passe"));

        // Immediate second request is throttled by cooldown
        assertFalse(authService.requestPasswordReset("zak.student@classlink.test"));
        assertEquals(3, transport.callCount.get());

        // 3. Publication notification invokes Mailjet even when legacy Inscription.notificationsActives is null
        ClasseRepository classeRepo = new ClasseRepositoryImpl(store);
        PublicationRepository pubRepo = new PublicationRepositoryImpl(store);
        NotificationService notifService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "https://classlink-ftd.onrender.com", 2
        );
        PublicationService pubService = new PublicationService(
                pubRepo, classeRepo, inscriptionRepository, utilisateurRepository, notifService
        );

        saveUser("prof-1", "Prof", "One", "prof1@classlink.test");
        Classe cls = new Classe();
        cls.setId("cls-pub");
        cls.setNom("Cloud");
        cls.setMatiere("Info");
        classeRepo.save(cls);

        Inscription teacherIns = new Inscription();
        teacherIns.setClasseId("cls-pub");
        teacherIns.setUtilisateurId("prof-1");
        teacherIns.setRole(RoleClasse.ENSEIGNANT);
        inscriptionRepository.save(teacherIns);

        Inscription legacyStudentIns = new Inscription();
        legacyStudentIns.setClasseId("cls-pub");
        legacyStudentIns.setUtilisateurId("uid-new");
        legacyStudentIns.setRole(RoleClasse.ETUDIANT);
        legacyStudentIns.setNotificationsActives(null); // legacy RTDB entry without explicit flag
        inscriptionRepository.save(legacyStudentIns);

        pubService.publierAnnonce("cls-pub", "prof-1", "Cours déplacé", "Salle B2", List.of());
        assertEquals(4, transport.callCount.get());
        List<Notification> studentNotifs = notificationRepository.findByUtilisateurId("uid-new");
        assertEquals(1, studentNotifs.size());
        assertEquals(EmailStatus.SENT, studentNotifs.get(0).getEmailStatus());
    }
}
