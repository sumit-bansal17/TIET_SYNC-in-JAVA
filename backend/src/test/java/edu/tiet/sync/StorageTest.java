package edu.tiet.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

class StorageTest {
    @TempDir Path directory;

    @Test
    void localStorageUsesDistinctSanitizedKeysAndPreservesBytes() throws Exception {
        var config = new Config(Map.of("NODE_ENV", "test", "TEST_UPLOADS_DIR", directory.toString()));
        byte[] bytes = "fixture attachment".getBytes(StandardCharsets.UTF_8);
        var file = new MockMultipartFile("attachment", "outline draft (v2).pdf", "application/pdf", bytes);
        try (var storage = new Storage(config)) {
            var first = storage.save(file, "attachments");
            var second = storage.save(file, "attachments");
            assertTrue(first.key().matches("attachments/outline_draft__v2__[-\\w]+\\.pdf"));
            assertNotEquals(first.key(), second.key());
            assertEquals("/uploads/" + first.key(), first.url());
            assertArrayEquals(bytes, Files.readAllBytes(directory.resolve(first.key())));
            storage.delete(first.key());
            storage.delete(first.key());
            assertFalse(Files.exists(directory.resolve(first.key())));
            assertArrayEquals(bytes, Files.readAllBytes(directory.resolve(second.key())));
        }
    }
}
