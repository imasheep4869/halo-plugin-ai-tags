package com.akvicor.aitags.importer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.util.StringUtils;

/**
 * 生成文章 slug 与合法的 metadata.name，规则与主题自带 sync 脚本保持一致，
 * 保证重复导入可按 slug 识别同一篇文章。
 */
public final class Slug {

    private static final Pattern SLUG_INVALID = Pattern.compile("[^a-z0-9\\u4e00-\\u9fff]+");
    private static final Pattern NAME_VALID = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");

    private Slug() {
    }

    public static String slugify(String value) {
        if (value == null) {
            return "";
        }
        String slug = SLUG_INVALID.matcher(value.trim().toLowerCase(Locale.ROOT)).replaceAll("-");
        slug = slug.replaceAll("^-+|-+$", "");
        return slug;
    }

    /** 非 ASCII slug 用稳定哈希生成合法 metadata.name，保证重复同步可识别。 */
    public static String safeName(String slug) {
        if (NAME_VALID.matcher(slug).matches()) {
            return slug;
        }
        return "post-" + sha1(slug).substring(0, 12);
    }

    public static String fallbackSlug(String title, String fileName) {
        String slug = slugify(StringUtils.hasText(title) ? title : fileName);
        if (!StringUtils.hasText(slug)) {
            slug = safeName(StringUtils.hasText(title) ? title : fileName);
        }
        return slug;
    }

    private static String sha1(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
