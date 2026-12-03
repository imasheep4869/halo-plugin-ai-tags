package com.akvicor.aitags.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.util.StringUtils;
import org.yaml.snakeyaml.Yaml;

/**
 * 解析 Markdown 文件头部的 YAML Front Matter。
 * 兼容字符串 / 列表形式的分类、标签；解析失败时退回纯正文，不阻断导入。
 */
public final class FrontMatter {

    private FrontMatter() {
    }

    /** 解析结果：frontmatter 键值 + 正文 Markdown。 */
    public static final class Parsed {
        public final Map<String, Object> data;
        public final String body;

        Parsed(Map<String, Object> data, String body) {
            this.data = data;
            this.body = body;
        }
    }

    public static Parsed parse(String markdown) {
        Map<String, Object> data = new LinkedHashMap<>();
        String body = markdown == null ? "" : markdown.strip();

        if (body.startsWith("---")) {
            int second = body.indexOf("\n---", 3);
            if (second > 0) {
                String header = body.substring(3, second).strip();
                body = body.substring(second + 4).strip();
                if (StringUtils.hasText(header)) {
                    try {
                        Object loaded = new Yaml().load(header);
                        if (loaded instanceof Map<?, ?> map) {
                            for (Map.Entry<?, ?> e : map.entrySet()) {
                                data.put(String.valueOf(e.getKey()), e.getValue());
                            }
                        }
                    } catch (Exception ignored) {
                        // frontmatter 不是合法 YAML：保留原文作为正文，避免误删
                        body = markdown == null ? "" : markdown.strip();
                    }
                }
            }
        }
        return new Parsed(data, body);
    }

    public static String asString(Map<String, Object> data, String key) {
        Object v = data.get(key);
        if (v == null) {
            return "";
        }
        return String.valueOf(v).trim();
    }

    public static List<String> asStringList(Map<String, Object> data, String key) {
        List<String> out = new ArrayList<>();
        Object v = data.get(key);
        if (v == null) {
            return out;
        }
        if (v instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && StringUtils.hasText(String.valueOf(item))) {
                    out.add(String.valueOf(item).trim());
                }
            }
        } else if (StringUtils.hasText(String.valueOf(v))) {
            for (String part : String.valueOf(v).split("[,，、;；]")) {
                if (StringUtils.hasText(part.trim())) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    public static Boolean asBoolean(Map<String, Object> data, String key, boolean defaultValue) {
        Object v = data.get(key);
        if (v == null) {
            return defaultValue;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim().toLowerCase();
        return switch (s) {
            case "true", "yes", "1", "on" -> Boolean.TRUE;
            case "false", "no", "0", "off" -> Boolean.FALSE;
            default -> defaultValue;
        };
    }
}
