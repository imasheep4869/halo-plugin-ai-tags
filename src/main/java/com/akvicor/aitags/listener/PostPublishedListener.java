package com.akvicor.aitags.listener;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import run.halo.app.event.post.PostPublishedEvent;

import com.akvicor.aitags.service.CoverGenerationService;
import com.akvicor.aitags.service.SummaryGenerationService;
import com.akvicor.aitags.service.TagGenerationService;

/**
 * Halo 在新快照发布后发送 PostPublishedEvent（包括 Markdown 导入直接发布）。
 * 普通更新也包含插件自身的字段回写，因此不订阅 PostUpdatedEvent。
 */
@Component
public class PostPublishedListener {

    private final TagGenerationService tagGenerationService;
    private final CoverGenerationService coverGenerationService;
    private final SummaryGenerationService summaryGenerationService;

    public PostPublishedListener(TagGenerationService tagGenerationService,
                                 CoverGenerationService coverGenerationService,
                                 SummaryGenerationService summaryGenerationService) {
        this.tagGenerationService = tagGenerationService;
        this.coverGenerationService = coverGenerationService;
        this.summaryGenerationService = summaryGenerationService;
    }

    @EventListener
    public void onPublished(PostPublishedEvent event) {
        String postName = event.getName();
        tagGenerationService.onPublished(postName);
        coverGenerationService.onPublished(postName);
        summaryGenerationService.onPublished(postName);
    }
}
