package com.callback.jd.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The original filename comes from the client, so it must never decide where a file is written.
 * Every stored file has to land directly inside ./data/resumes, whatever the name says.
 */
class LocalFileStorageServiceTest {

    private static final Path ROOT = Paths.get("./data/resumes").toAbsolutePath().normalize();

    private final LocalFileStorageService storage = new LocalFileStorageService();
    private final List<String> stored = new ArrayList<>();

    @AfterEach
    void deleteStoredFiles() {
        stored.forEach(storage::delete);
    }

    @Test
    void pathTraversalInTheFilenameCannotEscapeTheStorageDirectory() throws Exception {
        for (String name : new String[] {"../../../evil.pdf", "..\\..\\evil.pdf", "/etc/passwd", "sub/dir/cv.pdf", ".."}) {
            String key = store(name, "x");

            Path written = ROOT.resolve(key).normalize();
            assertThat(written.getParent()).as("parent for %s", name).isEqualTo(ROOT);
            assertThat(key).as("key for %s", name).doesNotContain("/", "\\");
            assertThat(Files.readString(written)).isEqualTo("x");
        }
    }

    @Test
    void twoUploadsWithTheSameNameGetDifferentKeys() throws Exception {
        String first = store("cv.pdf", "first");
        String second = store("cv.pdf", "second");

        assertThat(first).isNotEqualTo(second).endsWith("_cv.pdf");
        assertThat(Files.readString(ROOT.resolve(first))).isEqualTo("first");
        assertThat(Files.readString(ROOT.resolve(second))).isEqualTo("second");
    }

    @Test
    void aMissingFilenameStillGetsAUniqueKeyInsideTheStorageDirectory() throws Exception {
        // Spring reports a part with no filename as "", not null, so sanitize()'s "unnamed" branch
        // isn't reached and the key is just "<uuid>_". Still unique, still inside the directory.
        String key = store(null, "x");

        assertThat(key).matches("[0-9a-f-]{36}_");
        assertThat(ROOT.resolve(key).normalize().getParent()).isEqualTo(ROOT);
    }

    @Test
    void deleteRemovesTheFileAndToleratesAMissingOne() throws Exception {
        String key = store("cv.pdf", "x");

        storage.delete(key);
        storage.delete(key);

        assertThat(ROOT.resolve(key)).doesNotExist();
    }

    private String store(String originalName, String content) {
        String key = storage.store(new MockMultipartFile("file", originalName, "application/pdf", content.getBytes()), "a@example.com");
        stored.add(key);
        return key;
    }
}
