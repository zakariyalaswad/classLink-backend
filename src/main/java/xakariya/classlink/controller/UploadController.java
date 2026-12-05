package xakariya.classlink.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import xakariya.classlink.dto.Dtos.CloudinarySignatureRequest;
import xakariya.classlink.service.CloudinarySignatureService;

import java.util.Map;

/**
 * Provides short-lived signed upload parameters for Cloudinary without exposing the API secret to clients.
 */
@RestController
@RequestMapping("/api/uploads")
public class UploadController {

    private final CloudinarySignatureService signatureService;

    public UploadController(CloudinarySignatureService signatureService) {
        this.signatureService = signatureService;
    }

    @PostMapping("/cloudinary-signature")
    public ResponseEntity<?> signCloudinaryUpload(@RequestBody(required = false) CloudinarySignatureRequest req) {
        if (!signatureService.isConfigured()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "Le stockage de fichiers Cloudinary n'est pas configuré côté serveur."));
        }
        try {
            String folder = req != null ? req.folder : null;
            return ResponseEntity.ok(signatureService.signUpload(folder));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }
}
