package com.akvicor.aitags.listener;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import run.halo.app.event.post.PostPublishedEvent;
import run.halo.app.event.post.PostUpdatedEvent;

import com.akvicor.aitags.service.CoverGenerationService;
import com.akvicor.aitags.service.SummaryGenerationService;
import com.akvicor.aitags.service.TagGenerationService;

/**
 * 监听文章发布与更新事件：发布时提炼标签、补齐封面与简介；
 * 更新（含导入后二次保存）时仅补缺封面与简介，已有内容不会被覆盖。
 * 各流程异步执行，互不阻塞、互不影响。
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

    /**
     * 文章更新/保存时，对缺失封面、简介的文章做补齐；标签不在更新时重复提炼。
     * 服务内部会跳过已有封面与手写简介，不会覆盖人工内容。
     */
    @EventListener
    public void onUpdated(PostUpdatedEvent event) {
        String postName = event.getName();
        coverGenerationService.onPublished(postName);
        summaryGenerationService.onPublished(postName);
    }
}
