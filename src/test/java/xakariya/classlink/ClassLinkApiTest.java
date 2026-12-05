package xakariya.classlink;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestSupport.class)
class ClassLinkApiTest {

    @Autowired MockMvc mvc;

    private static RequestPostProcessor as(String uid) {
        return jwt().jwt(j -> j.subject(uid).claim("email", uid + "@mail.test").claim("email_verified", true));
    }

    private static RequestPostProcessor asUnverified(String uid) {
        return jwt().jwt(j -> j.subject(uid).claim("email", uid + "@mail.test").claim("email_verified", false));
    }

    private static RequestPostProcessor asNoVerifiedClaim(String uid) {
        return jwt().jwt(j -> j.subject(uid).claim("email", uid + "@mail.test"));
    }

    private static String parisIso(LocalDateTime dt) {
        return dt.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    private static LocalDateTime nowParis() {
        return LocalDateTime.now(ZoneId.of("Europe/Paris"));
    }

    private String json(String user, String method, String url, String body) throws Exception {
        var req = switch (method) {
            case "POST" -> post(url);
            case "PUT" -> put(url);
            default -> get(url);
        };
        return mvc.perform(req.with(as(user)).contentType(MediaType.APPLICATION_JSON).content(body == null ? "" : body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void requiresAuthentication() throws Exception {
        mvc.perform(get("/api/classes")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/nope").with(as("x"))).andExpect(status().is4xxClientError());
    }

    @Test
    void fullClassroomFlow() throws Exception {
        json("teacher", "POST", "/api/auth/register", "{\"nom\":\"Durand\",\"prenom\":\"Alice\"}");
        json("student", "POST", "/api/auth/register", "{\"nom\":\"Martin\",\"prenom\":\"Bob\"}");
        json("outsider", "POST", "/api/auth/register", "{\"nom\":\"Zed\",\"prenom\":\"Eve\"}");

        mvc.perform(get("/api/auth/me").with(as("teacher"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("teacher@mail.test"));

        // class creation + join by code
        String cls = json("teacher", "POST", "/api/classes", "{\"nom\":\"Maths\",\"matiere\":\"Math\"}");
        String classId = JsonPath.read(cls, "$.id");
        String code = JsonPath.read(cls, "$.codeAcces");
        mvc.perform(post("/api/classes/join").with(as("student")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"codeAcces\":\"" + code + "\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("ETUDIANT"));
        mvc.perform(post("/api/classes/join").with(as("student")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"codeAcces\":\"ZZZZZZ\"}")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/classes").with(as("student"))).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/api/classes/" + classId + "/members").with(as("teacher"))).andExpect(jsonPath("$", hasSize(2)));

        // access control
        mvc.perform(get("/api/classes/" + classId).with(as("outsider"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/classes/" + classId + "/members").with(as("outsider"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/classes/" + classId + "/publications").with(as("outsider"))).andExpect(status().isBadRequest());

        // publications
        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("student")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"DEVOIR\",\"titre\":\"x\",\"contenu\":\"y\"}")).andExpect(status().isBadRequest());
        json("teacher", "POST", "/api/classes/" + classId + "/publications",
                "{\"type\":\"ANNONCE\",\"titre\":\"Bienvenue\",\"contenu\":\"Hello\"}");
        String devoir = json("teacher", "POST", "/api/classes/" + classId + "/publications",
                "{\"type\":\"DEVOIR\",\"titre\":\"TP1\",\"contenu\":\"Exercices\",\"dateLimite\":\"2030-01-15T18:00:00\",\"bareme\":20}");
        String devoirId = JsonPath.read(devoir, "$.id");
        mvc.perform(get("/api/classes/" + classId + "/publications").with(as("student")))
                .andExpect(jsonPath("$", hasSize(2)));
        mvc.perform(get("/api/classes/" + classId + "/publications?type=DEVOIR").with(as("student")))
                .andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].dateLimite").value("2030-01-15T18:00:00"));

        // notifications for student (2 publications)
        mvc.perform(get("/api/notifications").with(as("student"))).andExpect(jsonPath("$", hasSize(2)));
        mvc.perform(get("/api/notifications").with(as("teacher"))).andExpect(jsonPath("$", hasSize(0)));

        // comments
        json("student", "POST", "/api/publications/" + devoirId + "/comments", "{\"contenu\":\"Question ?\"}");
        mvc.perform(get("/api/publications/" + devoirId + "/comments").with(as("teacher")))
                .andExpect(jsonPath("$", hasSize(1))).andExpect(jsonPath("$[0].nomAuteur", containsString("Martin")));

        // submission + grading
        String rem = json("student", "POST", "/api/assignments/" + devoirId + "/submissions", "{\"texte\":\"Ma reponse\"}");
        String remId = JsonPath.read(rem, "$.id");
        mvc.perform(get("/api/assignments/" + devoirId + "/submissions").with(as("student"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/assignments/" + devoirId + "/submissions").with(as("teacher"))).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(put("/api/submissions/" + remId + "/grade").with(as("student")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":20}")).andExpect(status().isBadRequest());
        json("teacher", "PUT", "/api/submissions/" + remId + "/grade", "{\"note\":16.5,\"correction\":\"Bien\"}");
        mvc.perform(get("/api/assignments/" + devoirId + "/my-submission").with(as("student")))
                .andExpect(jsonPath("$.note").value(16.5));
        mvc.perform(get("/api/students/grades").with(as("student"))).andExpect(jsonPath("$", hasSize(1)));

        // notifications read + test-email endpoint (unconfigured secret in test profile -> graceful FAILED response, 200 OK)
        mvc.perform(post("/api/notifications/mark-all-read").with(as("student"))).andExpect(status().isOk());
        mvc.perform(get("/api/notifications?unreadOnly=true").with(as("student"))).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(post("/api/notifications/test-email").with(as("teacher")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.destinataireEmail").value("test-recipient@classlink.test"))
                .andExpect(jsonPath("$.emailStatus").value("FAILED"))
                .andExpect(jsonPath("$.emailError", containsString("GOOGLE_SCRIPT_SECRET")));

        // settings / archive / regenerate code
        json("teacher", "PUT", "/api/classes/" + classId + "/settings", "{\"publicationAnnonces\":\"ENSEIGNANTS\"}");
        mvc.perform(get("/api/classes/" + classId + "/check-announcement-permission").with(as("student")))
                .andExpect(jsonPath("$.allowed").value(false));
        String newCode = JsonPath.read(json("teacher", "POST", "/api/classes/" + classId + "/regenerate-code", null), "$.codeAcces");
        mvc.perform(post("/api/classes/join").with(as("outsider")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"codeAcces\":\"" + code + "\"}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/classes/" + classId + "/archive").with(as("student"))).andExpect(status().isBadRequest());
        json("teacher", "PUT", "/api/classes/" + classId + "/archive?archivee=true", null);

        // profile + base64 photo + preferences
        json("student", "PUT", "/api/users/profile",
                "{\"prenom\":\"Robert\",\"photoUrl\":\"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=\"}");
        mvc.perform(get("/api/users/profile").with(as("student")))
                .andExpect(jsonPath("$.prenom").value("Robert"))
                .andExpect(jsonPath("$.photoUrl", startsWith("data:image/png;base64,")));
        mvc.perform(get("/api/classes/" + classId + "/members").with(as("teacher")))
                .andExpect(jsonPath("$[?(@.utilisateurId=='student')].photoUrlUtilisateur",
                        contains(startsWith("data:image/png;base64,"))));
        mvc.perform(get("/api/users/preferences").with(as("student"))).andExpect(jsonPath("$", hasSize(greaterThan(0))));
        mvc.perform(put("/api/users/preferences").with(as("student")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"NOUVEAU_DEVOIR\",\"dansApplication\":false,\"parEmail\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.dansApplication").value(false));

        // student leaves class -> removed from teacher's members list, class still exists for teacher
        mvc.perform(delete("/api/classes/" + classId + "/leave").with(as("teacher"))).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/classes/" + classId + "/leave").with(as("student"))).andExpect(status().isOk());
        mvc.perform(get("/api/classes/" + classId + "/members").with(as("teacher"))).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(get("/api/classes").with(as("student"))).andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/classes").with(as("teacher"))).andExpect(jsonPath("$", hasSize(1)));

        // teacher permanently deletes class
        mvc.perform(delete("/api/classes/" + classId).with(as("teacher"))).andExpect(status().isOk());
        mvc.perform(get("/api/classes").with(as("teacher"))).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void unverifiedEmailBlockedFromClassLinkApi() throws Exception {
        // Profile bootstrap is allowed right after Firebase signup before email verification
        mvc.perform(post("/api/auth/register").with(asUnverified("unv1"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Unv\",\"prenom\":\"One\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").with(asUnverified("unv1"))).andExpect(status().isOk());

        mvc.perform(post("/api/auth/register").with(asNoVerifiedClaim("unv2"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Unv\",\"prenom\":\"Two\"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").with(asNoVerifiedClaim("unv2"))).andExpect(status().isOk());

        for (RequestPostProcessor user : new RequestPostProcessor[]{asUnverified("unv1"), asNoVerifiedClaim("unv2")}) {
            mvc.perform(get("/api/classes").with(user))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
            mvc.perform(post("/api/classes").with(user).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"nom\":\"Blocked\",\"matiere\":\"Info\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
            mvc.perform(post("/api/classes/join").with(user).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"codeAcces\":\"ABC123\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
            mvc.perform(get("/api/notifications").with(user))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
            mvc.perform(get("/api/users/profile").with(user))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
            mvc.perform(post("/api/uploads/cloudinary-signature").with(user)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"folder\":\"classlink\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));
        }
    }

    @Test
    void cloudinarySignatureRequiresVerifiedUserAndNeverExposesSecret() throws Exception {
        // Unauthenticated rejected with 401
        mvc.perform(post("/api/uploads/cloudinary-signature")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder\":\"classlink\"}"))
                .andExpect(status().isUnauthorized());

        // Unverified rejected with 403 EMAIL_NOT_VERIFIED
        mvc.perform(post("/api/uploads/cloudinary-signature").with(asUnverified("unv_upload"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder\":\"classlink\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EMAIL_NOT_VERIFIED"));

        // Verified user receives short-lived signature payload without apiSecret
        mvc.perform(post("/api/uploads/cloudinary-signature").with(as("ver_upload"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder\":\"classlink/devoirs\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cloudName").value("test-cloud"))
                .andExpect(jsonPath("$.apiKey").value("test-api-key"))
                .andExpect(jsonPath("$.folder").value("classlink/devoirs"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty())
                .andExpect(jsonPath("$.signature").isNotEmpty())
                .andExpect(jsonPath("$.apiSecret").doesNotExist());

        // Invalid folder path rejected with 400
        mvc.perform(post("/api/uploads/cloudinary-signature").with(as("ver_upload"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder\":\"../secret\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void teacherCannotJoinOwnClassOrActAsStudent() throws Exception {
        json("t_role", "POST", "/api/auth/register", "{\"nom\":\"Prof\",\"prenom\":\"Jean\"}");
        json("s_role", "POST", "/api/auth/register", "{\"nom\":\"Eleve\",\"prenom\":\"Lea\"}");

        String cls = json("t_role", "POST", "/api/classes", "{\"nom\":\"Algo Role\",\"matiere\":\"Info\"}");
        String classId = JsonPath.read(cls, "$.id");
        String code = JsonPath.read(cls, "$.codeAcces");

        // Teacher cannot join own class with code
        mvc.perform(post("/api/classes/join").with(as("t_role")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"codeAcces\":\"" + code + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("enseignant")));

        // Even when archived, teacher still receives the teacher-role error
        json("t_role", "PUT", "/api/classes/" + classId + "/archive?archivee=true", null);
        mvc.perform(post("/api/classes/join").with(as("t_role")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"codeAcces\":\"" + code + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("enseignant")));
        json("t_role", "PUT", "/api/classes/" + classId + "/archive?archivee=false", null);

        // Student joins once, cannot join a second time
        mvc.perform(post("/api/classes/join").with(as("s_role")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"codeAcces\":\"" + code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("ETUDIANT"));
        mvc.perform(post("/api/classes/join").with(as("s_role")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"codeAcces\":\"" + code + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("déjà inscrit")));

        // Teacher creates DEVOIR, cannot submit as student
        String future = parisIso(nowParis().plusDays(2));
        String devoir = json("t_role", "POST", "/api/classes/" + classId + "/publications",
                "{\"type\":\"DEVOIR\",\"titre\":\"DM1\",\"contenu\":\"Sujet\",\"dateLimite\":\"" + future + "\",\"bareme\":20}");
        String devoirId = JsonPath.read(devoir, "$.id");

        mvc.perform(post("/api/assignments/" + devoirId + "/submissions").with(as("t_role"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"texte\":\"Tentative prof\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("étudiants")));

        // Student cannot execute teacher-only class operations
        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("s_role"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"COURS\",\"titre\":\"C1\",\"contenu\":\"Texte\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("s_role"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"DEVOIR\",\"titre\":\"D1\",\"contenu\":\"Texte\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/classes/" + classId + "/settings").with(as("s_role"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"codeAccesActif\":false}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/classes/" + classId + "/regenerate-code").with(as("s_role")))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/classes/" + classId + "/archive?archivee=true").with(as("s_role")))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/classes/" + classId).with(as("s_role")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void pastDateRejectedForDevoirAndCours() throws Exception {
        json("t_date", "POST", "/api/auth/register", "{\"nom\":\"Date\",\"prenom\":\"Prof\"}");
        String cls = json("t_date", "POST", "/api/classes", "{\"nom\":\"Calendrier QA\",\"matiere\":\"Maths\"}");
        String classId = JsonPath.read(cls, "$.id");

        String yesterday = parisIso(nowParis().minusDays(1));
        String oneHourAgo = parisIso(nowParis().minusHours(1));
        String inTwoDays = parisIso(nowParis().plusDays(2));

        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_date"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"DEVOIR\",\"titre\":\"Devoir passé\",\"contenu\":\"x\",\"dateLimite\":\"" + yesterday + "\",\"bareme\":20}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("antérieure")));

        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_date"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"DEVOIR\",\"titre\":\"Devoir -1h\",\"contenu\":\"x\",\"dateLimite\":\"" + oneHourAgo + "\",\"bareme\":20}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("antérieure")));

        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_date"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"COURS\",\"titre\":\"Cours passé\",\"contenu\":\"x\",\"dateLimite\":\"" + yesterday + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("antérieure")));

        for (String badBareme : new String[]{"0", "-5", "1500"}) {
            mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_date"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"type\":\"DEVOIR\",\"titre\":\"Mauvais bareme\",\"contenu\":\"x\",\"dateLimite\":\"" + inTwoDays + "\",\"bareme\":" + badBareme + "}"))
                    .andExpect(status().isBadRequest());
        }

        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_date"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"DEVOIR\",\"titre\":\"Devoir valide\",\"contenu\":\"x\",\"dateLimite\":\"" + inTwoDays + "\",\"bareme\":20}"))
                .andExpect(status().isOk());
    }

    @Test
    void duplicateClassNameConstraintPerUser() throws Exception {
        json("t_dup_a", "POST", "/api/auth/register", "{\"nom\":\"Alpha\",\"prenom\":\"Prof\"}");
        json("t_dup_b", "POST", "/api/auth/register", "{\"nom\":\"Beta\",\"prenom\":\"Prof\"}");

        String clsA = json("t_dup_a", "POST", "/api/classes", "{\"nom\":\"Algèbre Linéaire\",\"matiere\":\"Maths\"}");
        String classAId = JsonPath.read(clsA, "$.id");

        // Same user cannot create duplicate (exact, case-insensitive, extra spaces)
        for (String dup : new String[]{"Algèbre Linéaire", "algèbre linéaire", "  Algèbre   Linéaire  "}) {
            mvc.perform(post("/api/classes").with(as("t_dup_a")).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"nom\":\"" + dup + "\",\"matiere\":\"Maths\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("déjà une classe")));
        }

        // Archived class still blocks duplicate name for the same teacher
        json("t_dup_a", "PUT", "/api/classes/" + classAId + "/archive?archivee=true", null);
        mvc.perform(post("/api/classes").with(as("t_dup_a")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Algèbre Linéaire\",\"matiere\":\"Maths\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("archivée")));

        // Another user CAN create a class with the same name
        mvc.perform(post("/api/classes").with(as("t_dup_b")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Algèbre Linéaire\",\"matiere\":\"Maths\"}"))
                .andExpect(status().isOk());

        // Student in someone else's class "Physique" CAN still create their own "Physique" as teacher
        String clsPhys = json("t_dup_a", "POST", "/api/classes", "{\"nom\":\"Physique\",\"matiere\":\"Sciences\"}");
        String physCode = JsonPath.read(clsPhys, "$.codeAcces");
        json("t_dup_b", "POST", "/api/classes/join", "{\"codeAcces\":\"" + physCode + "\"}");
        mvc.perform(post("/api/classes").with(as("t_dup_b")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Physique\",\"matiere\":\"Sciences\"}"))
                .andExpect(status().isOk());

        // Permanently deleting the archived class frees the name for Teacher A
        mvc.perform(delete("/api/classes/" + classAId).with(as("t_dup_a"))).andExpect(status().isOk());
        mvc.perform(post("/api/classes").with(as("t_dup_a")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"nom\":\"Algèbre Linéaire\",\"matiere\":\"Maths\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void qaSecurityAndEdgeCases() throws Exception {
        json("t_sec", "POST", "/api/auth/register", "{\"nom\":\"Sec\",\"prenom\":\"Prof\"}");
        json("s_sec", "POST", "/api/auth/register", "{\"nom\":\"Sec\",\"prenom\":\"Eleve\"}");
        json("o_sec", "POST", "/api/auth/register", "{\"nom\":\"Sec\",\"prenom\":\"Intrus\"}");

        String cls = json("t_sec", "POST", "/api/classes", "{\"nom\":\"Sécurité QA\",\"matiere\":\"Info\"}");
        String classId = JsonPath.read(cls, "$.id");
        String code = JsonPath.read(cls, "$.codeAcces");
        json("s_sec", "POST", "/api/classes/join", "{\"codeAcces\":\"" + code + "\"}");

        String future = parisIso(nowParis().plusDays(3));
        String devoir = json("t_sec", "POST", "/api/classes/" + classId + "/publications",
                "{\"type\":\"DEVOIR\",\"titre\":\"TP Sécu\",\"contenu\":\"Analyse\",\"dateLimite\":\"" + future + "\",\"bareme\":20}");
        String devoirId = JsonPath.read(devoir, "$.id");

        // Outsider blocked on publication and comments
        mvc.perform(get("/api/publications/" + devoirId).with(as("o_sec"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/publications/" + devoirId + "/comments").with(as("o_sec"))).andExpect(status().isForbidden());

        // Empty announcement and empty submission rejected
        mvc.perform(post("/api/classes/" + classId + "/publications").with(as("t_sec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"ANNONCE\",\"titre\":\"\",\"contenu\":\"\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/assignments/" + devoirId + "/submissions").with(as("s_sec"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"texte\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // Submission + grading bounds + immutable after grading
        String rem = json("s_sec", "POST", "/api/assignments/" + devoirId + "/submissions", "{\"texte\":\"Rendu final\"}");
        String remId = JsonPath.read(rem, "$.id");
        mvc.perform(put("/api/submissions/" + remId + "/grade").with(as("t_sec"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":-1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/submissions/" + remId + "/grade").with(as("t_sec"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":25}"))
                .andExpect(status().isBadRequest());
        json("t_sec", "PUT", "/api/submissions/" + remId + "/grade", "{\"note\":15,\"correction\":\"OK\"}");

        mvc.perform(post("/api/assignments/" + devoirId + "/submissions").with(as("s_sec"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"texte\":\"Modification tardive\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("déjà été noté")));

        // Prevent open mail relay on test-email
        mvc.perform(post("/api/notifications/test-email?to=other@evil.test").with(as("t_sec")))
                .andExpect(status().isForbidden());

        // Per-class notifications toggle persists & suppresses notifications for that class
        mvc.perform(put("/api/classes/" + classId + "/notifications?actives=false").with(as("s_sec")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notificationsActives").value(false));
        int beforeCount = JsonPath.<java.util.List<?>>read(
                json("s_sec", "GET", "/api/notifications", null), "$").size();
        json("t_sec", "POST", "/api/classes/" + classId + "/publications",
                "{\"type\":\"ANNONCE\",\"titre\":\"Silencieuse\",\"contenu\":\"Test notif\"}");
        int afterCount = JsonPath.<java.util.List<?>>read(
                json("s_sec", "GET", "/api/notifications", null), "$").size();
        org.junit.jupiter.api.Assertions.assertEquals(beforeCount, afterCount);
    }

    @Test
    void securedEmailTestEndpointAndForgotPasswordEndpoint() throws Exception {
        // 1. POST /api/email/test requires authentication and ADMIN privileges
        mvc.perform(post("/api/email/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"to\":\"zakariyalaswad@gmail.com\"}"))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/email/test").with(as("regular_user"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"to\":\"zakariyalaswad@gmail.com\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorType").value("FORBIDDEN"));

        RequestPostProcessor asAdmin = jwt().jwt(j -> j
                .subject("admin-1")
                .claim("email", "admin@mail.test")
                .claim("email_verified", true)
                .claim("admin", true));

        mvc.perform(post("/api/email/test").with(asAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"to\":\"invalid-email\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorType").value("INVALID_RECIPIENT"));

        // With unconfigured Google Apps Script secret in test profile, returns structured 503 with requestId and zero secrets
        mvc.perform(post("/api/email/test").with(asAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"to\":\"zakariyalaswad@gmail.com\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.errorType").value("MISSING_CONFIGURATION"))
                .andExpect(jsonPath("$.message", containsString("GOOGLE_SCRIPT_SECRET")));

        // 2. POST /api/auth/forgot-password is public, validates email format, and returns generic response
        mvc.perform(post("/api/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"not-an-email\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"zakariyalaswad@gmail.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message", containsString("réinitialisation")));
    }
}
