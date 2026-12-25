package com.societix.platform.files.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.societix.platform.files.FilePurpose;
import com.societix.platform.files.RetentionClass;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

class LocalObjectStorageTest {

    private static final String KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    @TempDir
    Path root;

    @Test
    void anExpiredDownloadLinkIsRefused() throws IOException {
        UrlSigner signer = new UrlSigner(KEY);
        LocalDiskObjectStorage storage = new LocalDiskObjectStorage(root, "https://files.example", signer);
        LocalObjectController controller = new LocalObjectController(storage, signer, org.mockito.Mockito.mock(PendingUploadPublisher.class));
        UUID key = UUID.randomUUID();
        Files.createDirectories(storage.location(key).getParent());
        Files.write(storage.location(key), new byte[] {1});

        Map<String, String> live = query(storage.downloadUrl(key, "image/png", "photo.png", Duration.ofMinutes(5)).url());
        Map<String, String> expired = query(storage.downloadUrl(key, "image/png", "photo.png", Duration.ofSeconds(-5)).url());

        assertThat(download(controller, key, live).getStatusCode().value()).isEqualTo(200);
        assertThatThrownBy(() -> download(controller, key, expired))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode().value()).isEqualTo(403));
    }

    @Test
    void objectsAreStoredUnderTheirOpaqueKeyInsideTheRoot() {
        LocalDiskObjectStorage storage = new LocalDiskObjectStorage(root, "https://files.example", new UrlSigner(KEY));
        UUID key = UUID.randomUUID();

        assertThat(storage.location(key)).startsWithRaw(root.toAbsolutePath()).hasFileName(key.toString());
        assertThat(storage.uploadUrl(UUID.randomUUID(), key, "image/png", 10, Duration.ofMinutes(15)).url().toString())
                .startsWith("https://files.example/files/local/" + key + "?");
    }

    @Test
    void withoutASigningKeyNoLinkIsIssuedOrHonoured() {
        UrlSigner signer = new UrlSigner("");

        assertThat(signer.isConfigured()).isFalse();
        assertThat(signer.matches("anything", "GET")).isFalse();
        assertThatThrownBy(() -> signer.sign("GET"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        exception -> assertThat(exception.getStatusCode().value()).isEqualTo(503));
        assertThatThrownBy(() -> new UrlSigner("c2hvcnQ=")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void signaturesDependOnEveryPartAndItsBoundaries() {
        UrlSigner signer = new UrlSigner(KEY);

        assertThat(signer.matches(signer.sign("GET", "ab", "c"), "GET", "ab", "c")).isTrue();
        assertThat(signer.matches(signer.sign("GET", "ab", "c"), "GET", "a", "bc")).isFalse();
        assertThat(signer.matches(signer.sign("GET", "ab", "c"), "PUT", "ab", "c")).isFalse();
    }

    // Acceptance: each purpose carries a retention class, a size limit and an allow-list.
    @Test
    void everyPurposeHasALimitARetentionClassAndOnlyAllowListedTypes() {
        for (FilePurpose purpose : FilePurpose.values()) {
            assertThat(purpose.maxBytes()).as(purpose.name()).isBetween(1L, 50L * 1024 * 1024);
            assertThat(purpose.retentionClass()).isNotNull();
            assertThat(purpose.allows("application/zip")).isFalse();
            assertThat(purpose.allows("text/html")).isFalse();
        }
        assertThat(Arrays.stream(FilePurpose.values()).filter(purpose -> !purpose.clientUpload()))
                .containsExactly(FilePurpose.BILL_PDF, FilePurpose.REPORT_EXPORT);
        Instant from = Instant.parse("2026-12-23T00:00:00Z");
        assertThat(RetentionClass.TRANSIENT.deleteAfter(from)).isEqualTo("2026-12-30T00:00:00Z");
        assertThat(RetentionClass.OPERATIONAL.deleteAfter(from)).isEqualTo("2027-12-23T00:00:00Z");
        assertThat(RetentionClass.FINANCIAL.deleteAfter(from)).isEqualTo("2034-12-23T00:00:00Z");
        assertThat(RetentionClass.PERMANENT.deleteAfter(from)).isNull();
    }

    private static org.springframework.http.ResponseEntity<?> download(
            LocalObjectController controller, UUID key, Map<String, String> query) {
        return controller.download(key, Long.parseLong(query.get("expires")), query.get("type"), query.get("name"), query.get("sig"));
    }

    private static Map<String, String> query(URI url) {
        return UriComponentsBuilder.fromUri(url).build().getQueryParams().toSingleValueMap().entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                        entry -> java.net.URLDecoder.decode(entry.getValue(), java.nio.charset.StandardCharsets.UTF_8)));
    }
}
