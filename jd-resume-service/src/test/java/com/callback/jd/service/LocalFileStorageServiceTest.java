package com.callback.jd.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The original filename comes from the client, so it must never decide where a file is written.
 * Every stored file has to land directly inside the storage directory, whatever the name says.
 */
class LocalFileStorageServiceTest {

    @TempDir
    Path tempDir;

    private Path root;
    private LocalFileStorageService storage;

    @BeforeEach
    void setUp() {
        root = tempDir.resolve("resumes").toAbsolutePath().normalize();
        storage = new LocalFileStorageService(root);
    }

    @Test
    void pathTraversalInTheFilenameCannotEscapeTheStorageDirectory() throws Exception {
        for (String name : new String[] {"../../../evil.pdf", "..\\..\\evil.pdf", "/etc/passwd", "sub/dir/cv.pdf", ".."}) {
            String key = store(name, "x");

            Path written = root.resolve(key).normalize();
            assertThat(written.getParent()).as("parent for %s", name).isEqualTo(root);
            assertThat(key).as("key for %s", name).doesNotContain("/", "\\");
            assertThat(Files.readString(written)).isEqualTo("x");
        }
    }

    @Test
    void twoUploadsWithTheSameNameGetDifferentKeys() throws Exception {
        String first = store("cv.pdf", "first");
        String second = store("cv.pdf", "second");

        assertThat(first).isNotEqualTo(second).endsWith("_cv.pdf");
        assertThat(Files.readString(root.resolve(first))).isEqualTo("first");
        assertThat(Files.readString(root.resolve(second))).isEqualTo("second");
    }

    @Test
    void aMissingFilenameStillGetsAUniqueKeyInsideTheStorageDirectory() throws Exception {
        // Spring reports a part with no filename as "", not null, so sanitize()'s "unnamed" branch
        // isn't reached and the key is just "<uuid>_". Still unique, still inside the directory.
        String key = store(null, "x");

        assertThat(key).matches("[0-9a-f-]{36}_");
        assertThat(root.resolve(key).normalize().getParent()).isEqualTo(root);
    }

    @Test
    void deleteRemovesTheFileAndToleratesAMissingOne() throws Exception {
        String key = store("cv.pdf", "x");

        storage.delete(key);
        storage.delete(key);

        assertThat(root.resolve(key)).doesNotExist();
    }

    private String store(String originalName, String content) {
        return storage.store(new MockMultipartFile("file", originalName, "application/pdf", content.getBytes()), "a@example.com");
    }
}
