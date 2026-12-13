package com.akvicor.aitags.importer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImporterEndpointSymlinkTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectsIntermediateSymlinkEscapingRoot() throws Exception {
        Path root = tempDir.resolve("notes");
        Path sub = root.resolve("sub");
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(sub);
        Files.createDirectories(outside);

        Files.writeString(sub.resolve("safe.md"), "# Safe Note\nhello");
        Files.writeString(outside.resolve("secret.md"), "# Secret\nleaked");

        Path symlinkDir = sub.resolve("escape");
        Files.createSymbolicLink(symlinkDir, outside);

        ImporterEndpoint endpoint = new ImporterEndpoint(null, null, null);

        // Accessing intermediate symlink directory directly must fail
        List<ImporterItem> directEscape = endpoint.scanDirectory(root.toString(), "sub/escape");
        assertEquals(1, directEscape.size());
        assertTrue(directEscape.get(0).getError() != null && !directEscape.get(0).getError().isBlank());

        // Walking root must only return safe.md and never follow escape/secret.md
        List<ImporterItem> walked = endpoint.scanDirectory(root.toString(), "");
        assertEquals(1, walked.size());
        assertEquals("safe", walked.get(0).getTitle());
    }
}
