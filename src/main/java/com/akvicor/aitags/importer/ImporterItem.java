package com.akvicor.aitags.importer;

import java.util.ArrayList;
import java.util.List;

/**
 * 待导入笔记的统一数据模型。前端预览 / 后端扫描后填充，导入时回传后端落库。
 */
public class ImporterItem {

    /** 唯一标识：本地相对路径、服务器目录相对路径或远程链接 */
    private String key;
    /** 文章标题（必填） */
    private String title;
    /** 固定链接别名 slug */
    private String slug;
    /** Markdown 原文 */
    private String raw;
    /** 渲染后的 HTML（由前端 markdown-it 渲染后回传；可为空，后端按原文处理） */
    private String content;
    /** 封面图链接 */
    private String cover;
    /** 摘要 */
    private String excerpt;
    /** 分类名（显示名，不存在自动创建） */
    private List<String> categories = new ArrayList<>();
    /** 标签名（显示名，不存在自动创建） */
    private List<String> tags = new ArrayList<>();
    /** 是否直接发布；false 存草稿 */
    private Boolean publish = Boolean.TRUE;
    /** 来源：local / dir / remote */
    private String source;
    /** 原始路径或远程链接，用于清单展示与排错 */
    private String origin;
    /** 扫描或导入失败原因（成功为空） */
    private String error;

    public String getKey() { return key; }
    public void setKey(String key) { this.key = key; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getSlug() { return slug; }
    public void setSlug(String slug) { this.slug = slug; }

    public String getRaw() { return raw; }
    public void setRaw(String raw) { this.raw = raw; }

    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }

    public String getCover() { return cover; }
    public void setCover(String cover) { this.cover = cover; }

    public String getExcerpt() { return excerpt; }
    public void setExcerpt(String excerpt) { this.excerpt = excerpt; }

    public List<String> getCategories() { return categories; }
    public void setCategories(List<String> categories) { this.categories = categories == null ? new ArrayList<>() : categories; }

    public List<String> getTags() { return tags; }
    public void setTags(List<String> tags) { this.tags = tags == null ? new ArrayList<>() : tags; }

    public Boolean getPublish() { return publish; }
    public void setPublish(Boolean publish) { this.publish = publish; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }

    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
}
