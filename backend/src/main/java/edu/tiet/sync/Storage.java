package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.StorageOptions;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.http.ContentDisposition;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

final class Storage implements AutoCloseable {
    record Saved(String key, String url) {}
    private final Config config;
    private final S3Client s3;
    private final S3Presigner presigner;
    private com.google.cloud.storage.Storage googleStorage;

    Storage(Config config) {
        this.config = config;
        if (config.driver().equals("s3")) {
            var client = S3Client.builder().region(Region.of(config.region()))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
            var signer = S3Presigner.builder().region(Region.of(config.region()));
            String endpoint = config.get("STORAGE_ENDPOINT", "");
            if (truth(endpoint)) {
                URI uri = URI.create(endpoint);
                var pathStyle = S3Configuration.builder().pathStyleAccessEnabled(true)
                    .chunkedEncodingEnabled(false).build();
                client.endpointOverride(uri).serviceConfiguration(pathStyle);
                signer.endpointOverride(uri).serviceConfiguration(pathStyle);
            }
            s3 = client.build();
            presigner = signer.build();
        } else {
            s3 = null;
            presigner = null;
        }
    }

    private synchronized com.google.cloud.storage.Storage gcs() {
        if (googleStorage == null) googleStorage = StorageOptions.getDefaultInstance().getService();
        return googleStorage;
    }

    Saved save(MultipartFile file, String folder) throws IOException {
        require(file.getSize() <= config.uploadLimit(), 413, "File too large");
        String name = name(file.getOriginalFilename());
        String extension = extension(name);
        String safeName = name.substring(0, name.length() - extension.length()).replaceAll("[^a-zA-Z0-9_-]", "_");
        String key = folder + "/" + safeName + "_" + UUID.randomUUID() + extension;
        String mimeType = or(file.getContentType(), "application/octet-stream");
        return switch (config.driver()) {
            case "s3" -> {
                s3.putObject(request -> request.bucket(config.bucket()).key(key).contentType(mimeType),
                    RequestBody.fromBytes(file.getBytes()));
                yield new Saved(key, "https://" + config.bucket() + ".s3." + config.region() + ".amazonaws.com/" + key);
            }
            case "gcs" -> {
                gcs().create(BlobInfo.newBuilder(config.bucket(), key).setContentType(mimeType).build(), file.getBytes());
                yield new Saved(key, "https://storage.googleapis.com/" + config.bucket() + "/" + key);
            }
            default -> {
                Path target = path(key);
                Files.createDirectories(target.getParent());
                try (var content = file.getInputStream()) {
                    Files.copy(content, target);
                } catch (IOException error) {
                    Files.deleteIfExists(target);
                    throw error;
                }
                yield new Saved(key, "/uploads/" + key);
            }
        };
    }

    void delete(String key) {
        try {
            switch (config.driver()) {
                case "s3" -> s3.deleteObject(request -> request.bucket(config.bucket()).key(key));
                case "gcs" -> gcs().delete(BlobId.of(config.bucket(), key));
                default -> Files.deleteIfExists(path(key));
            }
        } catch (Exception error) {
            LOG.warn("Failed to delete stored file {}", key, error);
        }
    }

    Object download(Req r, String url, String folder, String original) throws IOException {
        String filename = name(url);
        String name = or(original, filename);
        String disposition = "attachment; filename=\"" + encode(name) + "\"";
        switch (config.driver()) {
            case "s3" -> {
                String signed = presigner.presignGetObject(request -> request.signatureDuration(Duration.ofMinutes(15))
                    .getObjectRequest(object -> object.bucket(config.bucket()).key(folder + "/" + filename)
                        .responseContentDisposition(disposition))).url().toString();
                return redirect(r, signed);
            }
            case "gcs" -> {
                String signed = gcs().signUrl(BlobInfo.newBuilder(config.bucket(), folder + "/" + filename).build(), 15, TimeUnit.MINUTES,
                    com.google.cloud.storage.Storage.SignUrlOption.withV4Signature(),
                    com.google.cloud.storage.Storage.SignUrlOption.withQueryParams(Map.of("response-content-disposition", disposition))).toString();
                return redirect(r, signed);
            }
            default -> {
                Path file = path(url.startsWith("/uploads/" + folder + "/") ? folder + "/" + filename : filename);
                require(Files.isRegularFile(file), 404, "File on disk not found");
                r.response.setHeader("Content-Disposition", ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString());
                r.response.setContentType(or(r.http.getServletContext().getMimeType(file.toString()), "application/octet-stream"));
                r.response.setContentLengthLong(Files.size(file));
                if (!r.http.getMethod().equals("HEAD")) Files.copy(file, r.response.getOutputStream());
                return null;
            }
        }
    }

    private Object redirect(Req r, String url) {
        r.response.setStatus(302);
        r.response.setHeader("Location", url);
        return null;
    }

    private Path path(String key) {
        Path target = config.uploads().resolve(key).normalize();
        if (!target.startsWith(config.uploads()) || target.equals(config.uploads())) throw new IllegalArgumentException("Invalid storage key");
        return target;
    }

    static String name(String path) {
        String value = or(path, "").replace('\\', '/');
        return value.substring(value.lastIndexOf('/') + 1);
    }

    static String extension(String path) {
        String filename = name(path);
        int index = filename.lastIndexOf('.');
        return index <= 0 ? "" : filename.substring(index);
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
            .replace("%21", "!").replace("%27", "'").replace("%28", "(").replace("%29", ")").replace("%7E", "~");
    }

    @Override public void close() {
        if (presigner != null) presigner.close();
        if (s3 != null) s3.close();
    }
}
