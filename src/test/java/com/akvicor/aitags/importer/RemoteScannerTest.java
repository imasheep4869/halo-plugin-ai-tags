package com.akvicor.aitags.importer;

import java.util.List;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteScannerTest {

    @Test
    void enforcesMaxGitFilesLimit() {
        RemoteScanner scanner = new RemoteScanner();
        StringBuilder tree = new StringBuilder("{\"tree\":[");
        for (int i = 0; i < RemoteScanner.MAX_GIT_FILES + 15; i++) {
            if (i > 0) {
                tree.append(',');
            }
            tree.append("{\"path\":\"docs/n").append(i).append(".md\"}");
        }
        tree.append("]}");

        List<ImporterItem> items = scanner
            .scanGitTree(tree.toString(), "o", "r", "main", "", url -> Mono.just("# Title\nhi"))
            .block();

        // MAX_GIT_FILES items + 1 truncation notice item
        assertEquals(RemoteScanner.MAX_GIT_FILES + 1, items.size());
        assertTrue(items.get(items.size() - 1).getError().contains("上限"));
    }

    @Test
    void enforcesMaxGitTotalBytesLimit() {
        RemoteScanner scanner = new RemoteScanner();
        StringBuilder tree = new StringBuilder("{\"tree\":[");
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                tree.append(',');
            }
            tree.append("{\"path\":\"docs/big").append(i).append(".md\"}");
        }
        tree.append("]}");

        String oneMb = "x".repeat(1024 * 1024);
        List<ImporterItem> items = scanner
            .scanGitTree(tree.toString(), "o", "r", "main", "", url -> Mono.just(oneMb))
            .block();

        assertTrue(items.stream().anyMatch(it -> it.getError() != null && it.getError().contains("总字节数超过上限")));
    }
}
