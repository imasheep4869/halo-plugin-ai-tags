package com.akvicor.aitags.service;

import java.util.List;

/**
 * 归类判定的文章信号载体。
 * 判定权重：标题 &gt; 标签 ≈ 简介 &gt; 目录大纲；长正文仅在前述信号缺失时兜底。
 *
 * @param title    文章标题
 * @param tags     标签词（展示名）
 * @param excerpt  AI 生成的文章简介
 * @param headings 正文目录大纲（小标题行拼接）
 * @param body     兜底正文片段
 * @param origin   来源 slug / 原始路径
 */
public record AssignContext(String title, List<String> tags, String excerpt,
                            String headings, String body, String origin) {

    public static AssignContext of(String title, List<String> tags, String excerpt,
                                   String headings, String body, String origin) {
        return new AssignContext(
            title == null ? "" : title,
            tags == null ? List.of() : tags,
            excerpt == null ? "" : excerpt,
            headings == null ? "" : headings,
            body == null ? "" : body,
            origin == null ? "" : origin);
    }
}
