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
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit, mocked-HTTPS, and embedded-HTTP integration tests for ClassLink emails
 * via Google Apps Script + Gmail:
 * 1. Correct JSON payload (secret, to, subject, html) & Content-Type header
 * 2. Successful JSON response handling and notification persistence
 * 3. Recipient email resolution (Utilisateur DB, Inscription fallback, Firebase Auth UID provider)
 * 4. Missing & invalid recipient email handling
 * 5. Unauthorized, missing secret, malformed JSON, HTML login page, quota, and script execution errors
 * 6. Secret sanitization (never leaked in errors, logs, or toString)
 * 7. Connect timeout vs ambiguous post-connect timeout (no blind duplicate retry) & transient retry recovery
 * 8. Redirect handling (mocked 302 -> GET & real embedded HttpServer 302 -> GET with Java HttpClient)
 * 9. Duplicate-send protection & manual retry behavior without duplicate notifications
 * 10. Registration, forgot-password, and publication notification email workflows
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

    record CapturedRequest(String method, URI uri, Map<String, String> headers, String jsonBody) {}

    /** Mocked HTTPS transport capturing every request sent to Google Apps Script. */
    static class MockAppsScriptTransport implements GoogleAppsScriptEmailSender.HttpTransport {
        final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger callCount = new AtomicInteger(0);
        volatile GoogleAppsScriptEmailSender.HttpTransport delegate =
                (method, uri, headers, body) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                        200,
                        "{\"success\":true,\"message\":\"Email sent\"}"
                );

        @Override
        public GoogleAppsScriptEmailSender.HttpExchangeResult execute(String method,
                                                                      URI uri,
                                                                      Map<String, String> headers,
                                                                      String jsonBody)
                throws IOException, InterruptedException {
            callCount.incrementAndGet();
            requests.add(new CapturedRequest(method, uri, new LinkedHashMap<>(headers), jsonBody));
            return delegate.execute(method, uri, headers, jsonBody);
        }
    }

    @Test
    void enforcesHttpsEndpointForNonLoopbackHosts() {
        assertThrows(IllegalArgumentException.class, () ->
                new GoogleAppsScriptEmailSender(
                        "http://script.google.com/macros/s/test/exec",
                        "secret-123",
                        15000,
                        2,
                        null
                )
        );
    }

    @Test
    void createsNotificationPersistsInStoreAndDeliversEmailViaGoogleAppsScript() throws Exception {
        saveUser("teacher-1", "Alice", "Durand", "alice.teacher@classlink.test");
        saveUser("student-1", "Bob", "Martin", "bob.student@classlink.test");

        MockAppsScriptTransport transport = new MockAppsScriptTransport();
        GoogleAppsScriptEmailSender sender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL,
                "gas_live_secret_123",
                15000,
                2,
                transport
        );
        NotificationService service = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "https://classlink-ftd.onrender.com", 2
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
        assertEquals("POST", req.method());
        assertEquals("https", req.uri().getScheme());
        assertEquals("script.google.com", req.uri().getHost());
        assertEquals("application/json", req.headers().get("Content-Type"));

        JsonNode payload = mapper.readTree(req.jsonBody());
        assertEquals("gas_live_secret_123", payload.get("secret").asText());
        assertEquals("bob.student@classlink.test", payload.get("to").asText());
        assertEquals("[ClassLink - Architecture Logicielle] Nouveau devoir : TP Spring <script>alert(1)</script>",
                payload.get("subject").asText());

        String html = payload.get("html").asText();
        assertTrue(html.contains("ClassLink"));
        assertTrue(html.contains("Bob Martin"));
        assertTrue(html.contains("Architecture Logicielle"));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>alert(1)</script>"));
        assertTrue(html.contains("https://classlink-ftd.onrender.com/classes/class-101?tab=WORK"));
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

        MockAppsScriptTransport transport = new MockAppsScriptTransport();
        GoogleAppsScriptEmailSender sender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "secret-123", 15000, 2, transport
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
    void handlesUnauthorizedMissingSecretMalformedJsonScriptErrorsAndMasksSecrets() {
        saveUser("student-err", "Sara", "Benali", "sara@classlink.test");
        String secretValue = "gas_SuperSecretToken987654";

        // A. Missing GOOGLE_SCRIPT_SECRET -> non-retryable, zero HTTP calls
        MockAppsScriptTransport missingSecretTransport = new MockAppsScriptTransport();
        GoogleAppsScriptEmailSender missingSecretSender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "", 15000, 2, missingSecretTransport
        );
        assertFalse(missingSecretSender.isConfigured());
        NotificationService missingSecretService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, missingSecretSender, "http://localhost:4200", 2
        );
        Notification missingSecretNotif = missingSecretService.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce Config", "Contenu", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, missingSecretNotif.getEmailStatus());
        assertEquals(0, missingSecretTransport.callCount.get());
        assertTrue(missingSecretNotif.getEmailError().contains("GOOGLE_SCRIPT_SECRET"));

        // B. Unauthorized response from Google Apps Script -> INVALID_SECRET, non-retryable, secret masked
        MockAppsScriptTransport authTransport = new MockAppsScriptTransport();
        authTransport.delegate = (method, uri, headers, body) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200,
                "{\"success\":false,\"message\":\"Unauthorized for secret " + secretValue + "\"}"
        );
        GoogleAppsScriptEmailSender sender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, secretValue, 15000, 3, authTransport
        );
        NotificationService authFailService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, sender, "http://localhost:4200", 3
        );
        Notification authFailed = authFailService.envoyerNotification(
                "student-err", "c1", "Sécurité", TypeNotification.NOUVELLE_ANNONCE,
                "Annonce Auth", "Contenu", "/classes/c1"
        );
        assertEquals(EmailStatus.FAILED, authFailed.getEmailStatus());
        assertEquals(1, authFailed.getEmailAttempts()); // Non-retryable
        assertFalse(authFailed.getEmailError().contains(secretValue));
        assertTrue(authFailed.getEmailError().contains("INVALID_SECRET"));
        assertTrue(authFailed.getEmailError().contains("***"));
        assertFalse(sender.toString().contains(secretValue));

        // C. Malformed JSON, empty 200, missing success boolean, and HTML sign-in page
        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(200, "not-json");
        GoogleAppsScriptEmailSender.EmailDeliveryException exMalformed = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.UNEXPECTED_RESPONSE_FORMAT, exMalformed.getErrorType());

        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(200, "");
        GoogleAppsScriptEmailSender.EmailDeliveryException exEmpty = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.UNEXPECTED_RESPONSE_FORMAT, exEmpty.getErrorType());

        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(200, "{\"message\":\"ok\"}");
        GoogleAppsScriptEmailSender.EmailDeliveryException exNoBool = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.UNEXPECTED_RESPONSE_FORMAT, exNoBool.getErrorType());

        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "<html><body>Sign in - accounts.google.com/ServiceLogin</body></html>"
        );
        GoogleAppsScriptEmailSender.EmailDeliveryException exHtmlAuth = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.SCRIPT_AUTHORIZATION_ERROR, exHtmlAuth.getErrorType());

        // D. Script execution errors: Missing email fields, Gmail quota exceeded, generic error
        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "{\"success\":false,\"message\":\"Missing email fields\"}"
        );
        GoogleAppsScriptEmailSender.EmailDeliveryException exFields = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.MISSING_EMAIL_FIELDS, exFields.getErrorType());

        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "{\"success\":false,\"message\":\"Service invoked too many times for one day: email.\"}"
        );
        GoogleAppsScriptEmailSender.EmailDeliveryException exQuota = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.GMAIL_QUOTA_EXCEEDED, exQuota.getErrorType());

        authTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "{\"success\":false,\"message\":\"Unexpected MailApp failure\"}"
        );
        GoogleAppsScriptEmailSender.EmailDeliveryException exScript = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> sender.sendHtmlEmailWithRetry("sara@classlink.test", "Subj", "<p>Hi</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.SCRIPT_EXECUTION_ERROR, exScript.getErrorType());
    }

    @Test
    void handlesTimeoutsTransientRetriesRedirectHandlingAndDuplicateProtection() {
        saveUser("student-retry", "Lucas", "Bernard", "lucas@classlink.test");

        // A. Ambiguous post-connect HttpTimeoutException is NOT blindly retried (prevents duplicate emails)
        MockAppsScriptTransport timeoutTransport = new MockAppsScriptTransport();
        timeoutTransport.delegate = (m, u, h, b) -> {
            throw new HttpTimeoutException("Read timed out after POST");
        };
        GoogleAppsScriptEmailSender timeoutSender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "secret-retry", 15000, 3, timeoutTransport
        );
        NotificationService timeoutService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, timeoutSender, "http://localhost:4200", 3
        );
        Notification timedOut = timeoutService.envoyerNotification(
                "student-retry", "c1", "Physique", TypeNotification.NOTE_PUBLIEE,
                "Note publiée", "Votre note est 18/20", "/classes/c1?tab=GRADES"
        );
        assertEquals(EmailStatus.FAILED, timedOut.getEmailStatus());
        assertEquals(1, timedOut.getEmailAttempts()); // Stopped after 1 attempt to prevent duplicate send
        assertEquals(1, timeoutTransport.callCount.get());

        // B. ConnectException / HttpConnectTimeoutException / HTTP 503 ARE retried safely
        MockAppsScriptTransport transientTransport = new MockAppsScriptTransport();
        AtomicInteger step = new AtomicInteger(0);
        transientTransport.delegate = (m, u, h, b) -> {
            int n = step.incrementAndGet();
            if (n == 1) {
                throw new HttpConnectTimeoutException("Connect timed out");
            }
            if (n == 2) {
                throw new ConnectException("Transient connection reset");
            }
            return new GoogleAppsScriptEmailSender.HttpExchangeResult(
                    200, "{\"success\":true,\"message\":\"Email sent\"}"
            );
        };
        GoogleAppsScriptEmailSender retrySender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "secret-retry", 15000, 3, transientTransport
        );
        GoogleAppsScriptEmailSender.EmailSendResult recovered = retrySender.sendHtmlEmailWithRetry(
                "lucas@classlink.test", "Test", "<p>Body</p>"
        );
        assertTrue(recovered.success());
        assertEquals(3, transientTransport.callCount.get());

        // C. Mocked 302 redirect (script.google.com -> script.googleusercontent.com) switches to GET without re-POSTing secret
        MockAppsScriptTransport redirectTransport = new MockAppsScriptTransport();
        redirectTransport.delegate = (method, uri, headers, body) -> {
            if ("POST".equals(method) && uri.getHost().equals("script.google.com")) {
                return new GoogleAppsScriptEmailSender.HttpExchangeResult(
                        302,
                        "",
                        "https://script.googleusercontent.com/macros/echo?user_content_key=xyz123"
                );
            }
            return new GoogleAppsScriptEmailSender.HttpExchangeResult(
                    200,
                    "{\"success\":true,\"message\":\"Email sent\"}"
            );
        };
        GoogleAppsScriptEmailSender redirectSender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "secret-redirect", 15000, 2, redirectTransport
        );
        GoogleAppsScriptEmailSender.EmailSendResult redirectResult = redirectSender.sendHtmlEmailWithRetry(
                "lucas@classlink.test", "Redirect Test", "<p>Redirect</p>"
        );
        assertTrue(redirectResult.success());
        assertEquals(2, redirectTransport.requests.size());
        assertEquals("POST", redirectTransport.requests.get(0).method());
        assertEquals("GET", redirectTransport.requests.get(1).method());
        assertEquals("script.googleusercontent.com", redirectTransport.requests.get(1).uri().getHost());
        assertNull(redirectTransport.requests.get(1).jsonBody());

        // D. Redirect to accounts.google.com triggers SCRIPT_AUTHORIZATION_ERROR
        redirectTransport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                302, "", "https://accounts.google.com/ServiceLogin"
        );
        GoogleAppsScriptEmailSender.EmailDeliveryException exLoginRedirect = assertThrows(
                GoogleAppsScriptEmailSender.EmailDeliveryException.class,
                () -> redirectSender.sendHtmlEmailWithRetry("lucas@classlink.test", "Auth Redirect", "<p>Test</p>")
        );
        assertEquals(GoogleAppsScriptEmailSender.EmailErrorType.SCRIPT_AUTHORIZATION_ERROR, exLoginRedirect.getErrorType());

        // E. Manual retry on failed notification + duplicate send prevention
        NotificationService retryNotifService = new NotificationService(
                notificationRepository, preferenceRepository, userEmailResolver,
                emailTemplateService, retrySender, "http://localhost:4200", 2
        );
        // Reset step so retry succeeds on first call
        step.set(5);
        Notification retried = retryNotifService.retryFailedEmail(timedOut.getId(), "student-retry");
        assertEquals(EmailStatus.SENT, retried.getEmailStatus());
        assertEquals(2, retried.getEmailAttempts());
        assertNull(retried.getEmailError());

        // Authorization check: another user cannot retry
        assertThrows(SecurityException.class, () -> retryNotifService.retryFailedEmail(timedOut.getId(), "other-uid"));

        // Duplicate prevention: re-invoking deliver or retry does NOT send another email
        int callsBeforeDup = transientTransport.callCount.get();
        retryNotifService.deliverEmailForNotification(timedOut.getId());
        retryNotifService.retryFailedEmail(timedOut.getId(), "student-retry");
        assertEquals(callsBeforeDup, transientTransport.callCount.get());
    }

    @Test
    void respectsDatabasePreferencesWhenUserDisablesEmailOrAppNotification() {
        saveUser("student-pref", "Emma", "Roux", "emma@classlink.test");
        preferenceRepository.save(new PreferenceNotification(
                null, "student-pref", TypeNotification.NOUVEAU_COMMENTAIRE, true, false
        ));

        MockAppsScriptTransport transport = new MockAppsScriptTransport();
        GoogleAppsScriptEmailSender sender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL, "secret-pref", 15000, 1, transport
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
    void deliversRealHttpRequestWithRedirectUsingJavaHttpClientAndSmokeTest() throws Exception {
        saveUser("student-http", "Nadia", "Khelifi", "nadia@classlink.test");

        AtomicReference<String> capturedContentType = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicInteger execPostHits = new AtomicInteger(0);
        AtomicInteger echoGetHits = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Simulate Google Apps Script /exec issuing HTTP 302 redirect to /echo
        server.createContext("/exec", exchange -> {
            execPostHits.incrementAndGet();
            capturedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

            int port = server.getAddress().getPort();
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/echo");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/echo", exchange -> {
            echoGetHits.incrementAndGet();
            byte[] resp = "{\"success\":true,\"message\":\"Email sent\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String localScriptUrl = "http://127.0.0.1:" + port + "/exec";

            GoogleAppsScriptEmailSender realHttpSender = new GoogleAppsScriptEmailSender(
                    localScriptUrl,
                    "gas_integration_secret",
                    15000,
                    1,
                    null
            );
            NotificationService service = new NotificationService(
                    notificationRepository, preferenceRepository, userEmailResolver,
                    emailTemplateService, realHttpSender, "https://classlink-ftd.onrender.com", 1, "qa@classlink.test"
            );

            // 1. Notification email over real HTTP socket following 302 redirect
            Notification sent = service.envoyerNotification(
                    "student-http", "class-42", "Informatique", TypeNotification.NOUVELLE_ANNONCE,
                    "Bienvenue en Informatique", "Le cours commence lundi à 9h.", "/classes/class-42"
            );

            assertEquals(EmailStatus.SENT, sent.getEmailStatus());
            assertEquals("nadia@classlink.test", sent.getDestinataireEmail());
            assertEquals(1, execPostHits.get());
            assertEquals(1, echoGetHits.get());
            assertEquals("application/json", capturedContentType.get());

            JsonNode payload = mapper.readTree(capturedBody.get());
            assertEquals("gas_integration_secret", payload.get("secret").asText());
            assertEquals("nadia@classlink.test", payload.get("to").asText());
            assertTrue(payload.get("html").asText().contains("Bienvenue en Informatique"));

            // 2. Smoke-test email (EMAIL_TEST_TO) over real HTTP socket
            Notification smoke = service.sendSmokeTestEmail("student-http", "");
            assertEquals(EmailStatus.SENT, smoke.getEmailStatus());
            assertEquals("qa@classlink.test", smoke.getDestinataireEmail());
            assertEquals(2, execPostHits.get());
            assertEquals(2, echoGetHits.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invokesEmailSenderOnRegistrationForgotPasswordAndPublicationNotifications() throws Exception {
        MockAppsScriptTransport transport = new MockAppsScriptTransport();
        GoogleAppsScriptEmailSender sender = new GoogleAppsScriptEmailSender(
                GoogleAppsScriptEmailSender.DEFAULT_GOOGLE_SCRIPT_URL,
                "gas_workflow_secret",
                15000,
                2,
                transport
        );
        AuthService authService = new AuthService(
                utilisateurRepository,
                preferenceRepository,
                sender,
                emailTemplateService,
                "https://classlink-ftd.onrender.com"
        );

        // 1. Registration triggers welcome email once (idempotent on duplicate call)
        Utilisateur registered = authService.inscrire("uid-new", "Laswad", "Zakariya", "zak.student@classlink.test");
        assertNotNull(registered);
        assertEquals(1, transport.callCount.get());
        JsonNode welcomePayload = mapper.readTree(transport.requests.get(0).jsonBody());
        assertEquals("gas_workflow_secret", welcomePayload.get("secret").asText());
        assertEquals("zak.student@classlink.test", welcomePayload.get("to").asText());
        assertTrue(welcomePayload.get("subject").asText().contains("Bienvenue"));

        // Duplicate inscrire call does not resend welcome email
        authService.inscrire("uid-new", "Laswad", "Zakariya", "zak.student@classlink.test");
        assertEquals(1, transport.callCount.get());

        // Registration still succeeds if Google Apps Script fails
        transport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "{\"success\":false,\"message\":\"Unauthorized\"}"
        );
        Utilisateur fallbackUser = authService.inscrire("uid-fail-mail", "Test", "User", "failmail@classlink.test");
        assertNotNull(fallbackUser);
        assertTrue(utilisateurRepository.findById("uid-fail-mail").isPresent());
        assertEquals(2, transport.callCount.get());

        // 2. Forgot password sends email for registered user, skips unknown email, and throttles repeats
        transport.delegate = (m, u, h, b) -> new GoogleAppsScriptEmailSender.HttpExchangeResult(
                200, "{\"success\":true,\"message\":\"Email sent\"}"
        );
        assertFalse(authService.requestPasswordReset("unknown@classlink.test"));
        assertEquals(2, transport.callCount.get());

        assertTrue(authService.requestPasswordReset("zak.student@classlink.test"));
        assertEquals(3, transport.callCount.get());
        JsonNode resetPayload = mapper.readTree(transport.requests.get(2).jsonBody());
        assertEquals("zak.student@classlink.test", resetPayload.get("to").asText());
        assertTrue(resetPayload.get("subject").asText().contains("mot de passe"));

        // Immediate second request is throttled by 60s cooldown
        assertFalse(authService.requestPasswordReset("zak.student@classlink.test"));
        assertEquals(3, transport.callCount.get());

        // 3. Publication notification invokes Google Apps Script even when legacy Inscription.notificationsActives is null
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
