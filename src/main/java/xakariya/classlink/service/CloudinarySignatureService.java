package xakariya.classlink.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Generates SHA-1 Cloudinary upload signatures on the server so the Cloudinary API secret
 * never leaves the backend.
 */
@Service
public class CloudinarySignatureService {

    private static final String DEFAULT_FOLDER = "classlink";
    private static final Pattern FOLDER_PATTERN = Pattern.compile("^[a-zA-Z0-9/_-]{1,100}$");

    private final String cloudName;
    private final String apiKey;
    private final String apiSecret;

    public CloudinarySignatureService(
            @Value("${cloudinary.cloud-name:}") String cloudName,
            @Value("${cloudinary.api-key:}") String apiKey,
            @Value("${cloudinary.api-secret:}") String apiSecret) {
        this.cloudName = cloudName != null ? cloudName.trim() : "";
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.apiSecret = apiSecret != null ? apiSecret.trim() : "";
    }

    public record SignaturePayload(
            String cloudName,
            String apiKey,
            String timestamp,
            String folder,
            String signature
    ) {}

    public boolean isConfigured() {
        return !cloudName.isBlank() && !apiKey.isBlank() && !apiSecret.isBlank();
    }

    public SignaturePayload signUpload(String rawFolder) {
        String folder = (rawFolder == null || rawFolder.isBlank()) ? DEFAULT_FOLDER : rawFolder.trim();
        if (!FOLDER_PATTERN.matcher(folder).matches() || folder.contains("..")) {
            throw new IllegalArgumentException("Nom de dossier Cloudinary invalide");
        }
        if (!isConfigured()) {
            throw new IllegalStateException("Cloudinary n'est pas configuré côté serveur.");
        }
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String toSign = "folder=" + folder + "&timestamp=" + timestamp + apiSecret;
        String signature = sha1Hex(toSign);
        return new SignaturePayload(cloudName, apiKey, timestamp, folder, signature);
    }

    private static String sha1Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Algorithme SHA-1 indisponible", e);
        }
    }
}
