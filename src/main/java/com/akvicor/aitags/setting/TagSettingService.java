package com.akvicor.aitags.setting;

import org.springframework.stereotype.Component;
import run.halo.app.plugin.ReactiveSettingFetcher;
import reactor.core.publisher.Mono;

/**
 * 读取并兜底插件配置。
 */
@Component
public class TagSettingService {

    private static final String GROUP = "default";

    private final ReactiveSettingFetcher settingFetcher;

    public TagSettingService(ReactiveSettingFetcher settingFetcher) {
        this.settingFetcher = settingFetcher;
    }

    public Mono<TagSettings> getSettings() {
        return settingFetcher.fetch(GROUP, TagSettings.class)
            .map(this::withDefaults)
            .defaultIfEmpty(withDefaults(new TagSettings()));
    }

    private TagSettings withDefaults(TagSettings settings) {
        if (settings == null) {
            settings = new TagSettings();
        }
        if (settings.getMaxTags() == null || settings.getMaxTags() < 1) {
            settings.setMaxTags(4);
        }
        if (settings.getMaxTags() > 10) {
            settings.setMaxTags(10);
        }
        if (settings.getTemperature() == null) {
            settings.setTemperature(0.3D);
        }
        if (settings.getCoverEnabled() == null) {
            settings.setCoverEnabled(Boolean.TRUE);
        }
        if (settings.getSummaryEnabled() == null) {
            settings.setSummaryEnabled(Boolean.TRUE);
        }
        Integer maxLength = settings.getSummaryMaxLength();
        if (maxLength == null || maxLength < 40) {
            maxLength = 100;
        }
        if (maxLength > 200) {
            maxLength = 200;
        }
        settings.setSummaryMaxLength(maxLength);
        if (settings.getAspectRatio() == null || settings.getAspectRatio().isBlank()) {
            settings.setAspectRatio("16:9");
        }
        if (settings.getCoverPrompt() == null || settings.getCoverPrompt().isBlank()) {
            settings.setCoverPrompt("为这篇知识类文章生成一张博客封面图，现代简约风格，干净浅色背景，构图居中平衡，画面中不要出现任何文字、字母、数字、水印，不要人物肖像。文章标题：{title}");
        }
        return settings;
    }
}
