package com.akvicor.aitags.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlSanitizerTest {

    @Test
    void stripsXssVectorsAndPreservesSafeMarkup() {
        String dirty = "<h2>Title</h2><p>Hello <a href=\"javascript:alert(1)\">bad</a> "
            + "<a href=\"https://example.com\">good</a></p>"
            + "<script>alert(1)</script><img src=x onerror=\"alert(2)\">";
        String clean = HtmlSanitizer.sanitize(dirty);
        assertTrue(clean.contains("<h2>Title</h2>"));
        assertTrue(clean.contains("https://example.com"));
        assertFalse(clean.contains("<script"));
        assertFalse(clean.contains("onerror"));
        assertFalse(clean.contains("javascript:"));
    }
}
