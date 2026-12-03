package com.akvicor.aitags.service;

import java.util.LinkedHashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 Markdown 正文中抽取小标题大纲（# ~ ######），作为归类的辅助信号。
 * 只保留标题文本，去掉 Markdown 行内符号，去重并限长。
 */
public final class OutlineExtractor {

    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern MD_INLINE = Pattern.compile("[*`\\[\\]()#>&]");
    private static final int MAX_HEADINGS = 12;
    private static final int MAX_LENGTH = 300;

    private OutlineExtractor() {
    }

    public static String extract(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String line : markdown.split("\\r?\\n")) {
            Matcher m = HEADING.matcher(line.trim());
            if (m.matches()) {
                String heading = MD_INLINE.matcher(m.group(1)).replaceAll("").trim();
                if (!heading.isEmpty()) {
                    seen.add(heading);
                }
            }
            if (seen.size() >= MAX_HEADINGS) {
                break;
            }
        }
        String joined = String.join(" / ", seen);
        return joined.length() > MAX_LENGTH ? joined.substring(0, MAX_LENGTH) : joined;
    }
}
