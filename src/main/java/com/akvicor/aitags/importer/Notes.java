package com.akvicor.aitags.importer;

import org.springframework.util.StringUtils;

/**
 * 把一段 Markdown 文本解析为待导入条目，统一 frontmatter 提取与 slug 生成规则。
 */
public final class Notes {

    private Notes() {
    }

    /**
     * @param source 来源标记：local / dir / remote
     * @param origin 原始路径或远程链接
     * @param fileName 文件名（用于标题 / slug 兜底），可为空
     * @param raw    Markdown 原文
     */
    public static ImporterItem toItem(String source, String origin, String fileName, String raw) {
        ImporterItem item = new ImporterItem();
        item.setSource(source);
        item.setOrigin(origin);
        item.setRaw(raw == null ? "" : raw.strip());

        FrontMatter.Parsed parsed = FrontMatter.parse(raw);
        String title = FrontMatter.asString(parsed.data, "title");
        if (!StringUtils.hasText(title) && StringUtils.hasText(fileName)) {
            title = fileName.replaceAll("\\.md$", "");
        }
        item.setTitle(title);

        String slug = FrontMatter.asString(parsed.data, "slug");
        if (!StringUtils.hasText(slug)) {
            slug = Slug.fallbackSlug(title, fileName == null ? origin : fileName);
        }
        item.setSlug(Slug.slugify(slug));

        item.setCover(FrontMatter.asString(parsed.data, "cover"));
        item.setExcerpt(FrontMatter.asString(parsed.data, "excerpt"));
        item.setCategories(FrontMatter.asStringList(parsed.data, "categories"));
        item.setTags(FrontMatter.asStringList(parsed.data, "tags"));
        item.setPublish(FrontMatter.asBoolean(parsed.data, "publish", Boolean.TRUE));
        item.setRaw(parsed.body);

        if (!StringUtils.hasText(item.getSlug())) {
            item.setSlug(Slug.safeName(title));
        }
        return item;
    }
}
