package xakariya.classlink.service;

import org.springframework.stereotype.Service;
import xakariya.classlink.domain.enums.TypeNotification;
import xakariya.classlink.domain.model.Notification;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Generates responsive, HTML-escaped ClassLink notification emails (HTML + plain-text fallback).
 */
@Service
public class EmailTemplateService {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy 'à' HH:mm");

    public String buildSubject(Notification notif) {
        String title = notif.getTitre() != null && !notif.getTitre().isBlank()
                ? notif.getTitre().trim()
                : "Nouvelle notification";
        String className = notif.getNomClasse() != null ? notif.getNomClasse().trim() : "";
        if (!className.isEmpty()) {
            return "[ClassLink - " + className + "] " + title;
        }
        return "[ClassLink] " + title;
    }

    public String buildActionUrl(String frontendBaseUrl, Notification notif) {
        String base = (frontendBaseUrl == null || frontendBaseUrl.isBlank())
                ? "http://localhost:4200"
                : frontendBaseUrl.trim().replaceAll("/+$", "");
        String target = notif.getLienCible();
        if (target == null || target.isBlank()) {
            if (notif.getClasseId() != null && !notif.getClasseId().isBlank()) {
                target = "/classes/" + notif.getClasseId();
            } else {
                target = "/notifications";
            }
        } else if (!target.startsWith("/") && !target.startsWith("http")) {
            target = "/" + target;
        }
        return target.startsWith("http") ? target : (base + target);
    }

    public String buildHtmlEmail(Notification notif, String recipientName, String frontendBaseUrl) {
        String safeRecipient = escapeHtml(recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur");
        String safeTitle = escapeHtml(notif.getTitre() != null && !notif.getTitre().isBlank() ? notif.getTitre() : "Notification ClassLink");
        String safeMessage = escapeHtml(notif.getMessage() != null ? notif.getMessage() : "").replace("\n", "<br/>");
        String safeClass = escapeHtml(notif.getNomClasse() != null ? notif.getNomClasse().trim() : "");
        String safeBadge = escapeHtml(typeLabel(notif.getType()));
        LocalDateTime created = notif.getDateCreation() != null ? notif.getDateCreation() : LocalDateTime.now();
        String safeDate = escapeHtml(created.format(DATE_FORMATTER));
        String safeActionUrl = escapeHtml(buildActionUrl(frontendBaseUrl, notif));

        String classBlock = safeClass.isEmpty()
                ? ""
                : "<p style=\"margin:0 0 8px 0;font-size:12px;font-weight:700;color:#2454d6;text-transform:uppercase;letter-spacing:0.6px;\">"
                  + "Classe : " + safeClass + "</p>";

        return "<!DOCTYPE html>"
                + "<html lang=\"fr\">"
                + "<head><meta charset=\"UTF-8\"/><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\"/>"
                + "<title>" + safeTitle + "</title></head>"
                + "<body style=\"margin:0;padding:0;background-color:#f5f7fb;font-family:'Segoe UI',Roboto,Helvetica,Arial,sans-serif;color:#182033;\">"
                + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" style=\"background-color:#f5f7fb;padding:28px 14px;\">"
                + "<tr><td align=\"center\">"
                + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" style=\"max-width:580px;background-color:#ffffff;border-radius:18px;overflow:hidden;border:1px solid #e2e8f0;box-shadow:0 4px 14px rgba(24,32,51,0.06);\">"
                + renderHeader(safeBadge)
                // Body
                + "<tr><td style=\"padding:28px;\">"
                + "<p style=\"margin:0 0 14px 0;font-size:14px;color:#475569;\">Bonjour <strong>" + safeRecipient + "</strong>,</p>"
                + classBlock
                + "<h1 style=\"margin:0 0 14px 0;font-size:19px;line-height:1.35;font-weight:800;color:#182033;\">" + safeTitle + "</h1>"
                + "<div style=\"background-color:#f8faff;border-left:4px solid #2454d6;border-radius:10px;padding:16px 18px;margin:0 0 20px 0;font-size:14px;line-height:1.6;color:#334155;\">"
                + safeMessage
                + "</div>"
                + "<p style=\"margin:0 0 22px 0;font-size:12px;color:#64748b;\">Date : " + safeDate + "</p>"
                + renderActionButton(safeActionUrl, "Ouvrir dans ClassLink")
                + "</td></tr>"
                + renderFooter("Cet email a été envoyé automatiquement par ClassLink suite à une notification dans votre espace.<br/>"
                        + "Vous pouvez gérer vos préférences de notification depuis les paramètres de votre compte ClassLink.")
                + "</table>"
                + "</td></tr></table>"
                + "</body></html>";
    }

    public String buildWelcomeSubject() {
        return "[ClassLink] Bienvenue sur ClassLink";
    }

    public String buildWelcomeHtmlEmail(String recipientName, String frontendBaseUrl) {
        String safeRecipient = escapeHtml(recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur");
        String safeActionUrl = escapeHtml(normalizeBaseUrl(frontendBaseUrl) + "/login");
        return wrapEmailDocument(
                buildWelcomeSubject(),
                "Bienvenue",
                "<p style=\"margin:0 0 14px 0;font-size:14px;color:#475569;\">Bonjour <strong>" + safeRecipient + "</strong>,</p>"
                        + "<h1 style=\"margin:0 0 14px 0;font-size:19px;line-height:1.35;font-weight:800;color:#182033;\">Votre compte ClassLink est prêt</h1>"
                        + "<div style=\"background-color:#f8faff;border-left:4px solid #2454d6;border-radius:10px;padding:16px 18px;margin:0 0 20px 0;font-size:14px;line-height:1.6;color:#334155;\">"
                        + "Votre profil ClassLink a bien été créé. Une fois votre adresse email vérifiée, vous pourrez rejoindre vos classes, consulter les cours, remettre vos devoirs et recevoir les notifications importantes."
                        + "</div>"
                        + renderActionButton(safeActionUrl, "Accéder à ClassLink"),
                "Cet email a été envoyé automatiquement par ClassLink lors de la création de votre profil."
        );
    }

    public String buildWelcomePlainTextEmail(String recipientName, String frontendBaseUrl) {
        String name = recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur";
        String actionUrl = normalizeBaseUrl(frontendBaseUrl) + "/login";
        return "Bonjour " + name + ",\n\n"
                + "Bienvenue sur ClassLink !\n"
                + "Votre profil ClassLink a bien été créé.\n\n"
                + "Accéder à ClassLink : " + actionUrl + "\n\n"
                + "— L'équipe ClassLink";
    }

    public String buildPasswordResetSubject() {
        return "[ClassLink] Réinitialisation de votre mot de passe";
    }

    public String buildPasswordResetHtmlEmail(String recipientName, String frontendBaseUrl) {
        String safeRecipient = escapeHtml(recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur");
        String safeLoginUrl = escapeHtml(normalizeBaseUrl(frontendBaseUrl) + "/login");
        String safeDate = escapeHtml(LocalDateTime.now().format(DATE_FORMATTER));
        return wrapEmailDocument(
                buildPasswordResetSubject(),
                "Sécurité",
                "<p style=\"margin:0 0 14px 0;font-size:14px;color:#475569;\">Bonjour <strong>" + safeRecipient + "</strong>,</p>"
                        + "<h1 style=\"margin:0 0 14px 0;font-size:19px;line-height:1.35;font-weight:800;color:#182033;\">Demande de réinitialisation de mot de passe</h1>"
                        + "<div style=\"background-color:#f8faff;border-left:4px solid #2454d6;border-radius:10px;padding:16px 18px;margin:0 0 20px 0;font-size:14px;line-height:1.6;color:#334155;\">"
                        + "Une demande de réinitialisation de mot de passe a été effectuée pour votre compte ClassLink le " + safeDate + ".<br/><br/>"
                        + "Un lien sécurisé Firebase Authentication vous a été envoyé séparément pour choisir un nouveau mot de passe. "
                        + "Si vous ne le voyez pas, pensez à vérifier votre dossier Spam ou Courrier indésirable."
                        + "</div>"
                        + "<p style=\"margin:0 0 22px 0;font-size:12px;color:#64748b;\">Si vous n'êtes pas à l'origine de cette demande, vous pouvez ignorer cet email en toute sécurité.</p>"
                        + renderActionButton(safeLoginUrl, "Retour à la connexion"),
                "Cet email de sécurité a été envoyé automatiquement par ClassLink suite à une demande de mot de passe oublié."
        );
    }

    public String buildPasswordResetPlainTextEmail(String recipientName, String frontendBaseUrl) {
        String name = recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur";
        String loginUrl = normalizeBaseUrl(frontendBaseUrl) + "/login";
        return "Bonjour " + name + ",\n\n"
                + "Une demande de réinitialisation de mot de passe a été effectuée pour votre compte ClassLink.\n"
                + "Un lien sécurisé Firebase Authentication vous a été envoyé séparément pour définir un nouveau mot de passe (pensez à vérifier vos spams).\n\n"
                + "Si vous n'êtes pas à l'origine de cette demande, ignorez simplement cet email.\n\n"
                + "Connexion ClassLink : " + loginUrl + "\n\n"
                + "— L'équipe ClassLink";
    }

    public String buildTestSubject() {
        return "[ClassLink] Test de configuration Mailjet";
    }

    public String buildTestHtmlEmail(String recipientEmail, String senderEmail) {
        String safeRecipient = escapeHtml(recipientEmail != null ? recipientEmail : "");
        String safeSender = escapeHtml(senderEmail != null ? senderEmail : "");
        String safeDate = escapeHtml(LocalDateTime.now().format(DATE_FORMATTER));
        return wrapEmailDocument(
                buildTestSubject(),
                "Diagnostic",
                "<h1 style=\"margin:0 0 14px 0;font-size:19px;line-height:1.35;font-weight:800;color:#182033;\">Test d'envoi Mailjet réussi</h1>"
                        + "<div style=\"background-color:#f8faff;border-left:4px solid #2454d6;border-radius:10px;padding:16px 18px;margin:0 0 20px 0;font-size:14px;line-height:1.6;color:#334155;\">"
                        + "Cet email confirme que le backend ClassLink a envoyé une requête valide à l'API Mailjet v3.1 (HTTPS port 443).<br/><br/>"
                        + "<strong>Expéditeur :</strong> " + safeSender + "<br/>"
                        + "<strong>Destinataire :</strong> " + safeRecipient + "<br/>"
                        + "<strong>Date serveur :</strong> " + safeDate
                        + "</div>",
                "Email de test envoyé par le endpoint sécurisé POST /api/email/test de ClassLink."
        );
    }

    public String buildTestPlainTextEmail(String recipientEmail, String senderEmail) {
        String dateStr = LocalDateTime.now().format(DATE_FORMATTER);
        return "Test d'envoi Mailjet ClassLink\n"
                + "----------------------------------------\n"
                + "Expéditeur : " + (senderEmail != null ? senderEmail : "") + "\n"
                + "Destinataire : " + (recipientEmail != null ? recipientEmail : "") + "\n"
                + "Date serveur : " + dateStr + "\n\n"
                + "Cet email confirme que le backend ClassLink communique avec l'API Mailjet v3.1 over HTTPS.\n";
    }

    private static String normalizeBaseUrl(String frontendBaseUrl) {
        return (frontendBaseUrl == null || frontendBaseUrl.isBlank())
                ? "http://localhost:4200"
                : frontendBaseUrl.trim().replaceAll("/+$", "");
    }

    private String wrapEmailDocument(String title, String badge, String bodyHtml, String footerText) {
        return "<!DOCTYPE html>"
                + "<html lang=\"fr\">"
                + "<head><meta charset=\"UTF-8\"/><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\"/>"
                + "<title>" + escapeHtml(title) + "</title></head>"
                + "<body style=\"margin:0;padding:0;background-color:#f5f7fb;font-family:'Segoe UI',Roboto,Helvetica,Arial,sans-serif;color:#182033;\">"
                + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" style=\"background-color:#f5f7fb;padding:28px 14px;\">"
                + "<tr><td align=\"center\">"
                + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" style=\"max-width:580px;background-color:#ffffff;border-radius:18px;overflow:hidden;border:1px solid #e2e8f0;box-shadow:0 4px 14px rgba(24,32,51,0.06);\">"
                + renderHeader(escapeHtml(badge))
                + "<tr><td style=\"padding:28px;\">" + bodyHtml + "</td></tr>"
                + renderFooter(footerText)
                + "</table>"
                + "</td></tr></table>"
                + "</body></html>";
    }

    private String renderHeader(String safeBadge) {
        return "<tr><td style=\"background:linear-gradient(90deg,#2454d6,#3b6ef5);padding:22px 28px;color:#ffffff;\">"
                + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\"><tr>"
                + "<td><span style=\"display:inline-block;width:30px;height:30px;line-height:30px;text-align:center;border-radius:8px;background-color:#ffffff;color:#2454d6;font-weight:800;font-size:16px;margin-right:10px;\">C</span>"
                + "<span style=\"font-size:20px;font-weight:800;vertical-align:middle;letter-spacing:-0.3px;\">ClassLink</span></td>"
                + "<td align=\"right\"><span style=\"display:inline-block;background-color:rgba(255,255,255,0.18);color:#ffffff;font-size:11px;font-weight:700;padding:4px 10px;border-radius:999px;text-transform:uppercase;\">"
                + safeBadge + "</span></td>"
                + "</tr></table>"
                + "</td></tr>";
    }

    private String renderActionButton(String safeActionUrl, String label) {
        return "<table role=\"presentation\" cellspacing=\"0\" cellpadding=\"0\"><tr>"
                + "<td style=\"border-radius:12px;background-color:#2454d6;\">"
                + "<a href=\"" + safeActionUrl + "\" target=\"_blank\" rel=\"noopener\" "
                + "style=\"display:inline-block;padding:12px 24px;font-size:13px;font-weight:700;color:#ffffff;text-decoration:none;border-radius:12px;\">"
                + escapeHtml(label) + "</a>"
                + "</td></tr></table>";
    }

    private String renderFooter(String footerText) {
        return "<tr><td style=\"background-color:#f8fafc;border-top:1px solid #e2e8f0;padding:16px 28px;text-align:center;font-size:11px;color:#94a3b8;line-height:1.5;\">"
                + footerText
                + "</td></tr>";
    }

    public String buildPlainTextEmail(Notification notif, String recipientName, String frontendBaseUrl) {
        String name = recipientName != null && !recipientName.isBlank() ? recipientName : "Utilisateur";
        String title = notif.getTitre() != null ? notif.getTitre() : "Notification ClassLink";
        String message = notif.getMessage() != null ? notif.getMessage() : "";
        String className = notif.getNomClasse() != null && !notif.getNomClasse().isBlank()
                ? "Classe : " + notif.getNomClasse().trim() + "\n"
                : "";
        LocalDateTime created = notif.getDateCreation() != null ? notif.getDateCreation() : LocalDateTime.now();
        String dateStr = created.format(DATE_FORMATTER);
        String actionUrl = buildActionUrl(frontendBaseUrl, notif);

        return "Bonjour " + name + ",\n\n"
                + className
                + title + "\n"
                + "----------------------------------------\n"
                + message + "\n"
                + "----------------------------------------\n"
                + "Date : " + dateStr + "\n\n"
                + "Ouvrir dans ClassLink : " + actionUrl + "\n\n"
                + "— L'équipe ClassLink";
    }

    public static String escapeHtml(String input) {
        if (input == null) return "";
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private String typeLabel(TypeNotification type) {
        if (type == null) return "Notification";
        return switch (type) {
            case NOUVELLE_ANNONCE -> "Annonce";
            case NOUVEAU_COURS -> "Cours";
            case NOUVEAU_DEVOIR -> "Devoir";
            case RAPPEL_ECHEANCE -> "Échéance";
            case NOUVEAU_COMMENTAIRE -> "Commentaire";
            case NOUVELLE_REMISE -> "Remise";
            case NOTE_PUBLIEE -> "Note publiée";
        };
    }
}
