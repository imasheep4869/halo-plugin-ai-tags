package com.akvicor.aitags.service;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.aifoundation.chat.GenerateTextResult;
import run.halo.aifoundation.chat.LanguageModel;
import run.halo.aifoundation.image.GenerateImageRequest;
import run.halo.aifoundation.image.GenerateImageResult;
import run.halo.aifoundation.image.ImageGenerationModel;
import run.halo.aifoundation.media.GeneratedFile;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.content.Post;
import run.halo.app.core.extension.content.Snapshot;
import run.halo.app.core.extension.content.Tag;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.event.post.PostPublishedEvent;
import run.halo.app.event.post.PostUpdatedEvent;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.endpoint.AdminEndpoint;
import com.akvicor.aitags.importer.ImporterService;
import com.akvicor.aitags.importer.Notes;
import com.akvicor.aitags.listener.PostPublishedListener;
import com.akvicor.aitags.security.TaskRegistry;
import com.akvicor.aitags.setting.TagSettingService;
import com.akvicor.aitags.setting.TagSettings;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PostGenerationTest {
    private static final String NAME = "ai-notes";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final PostContentService contents = mock(PostContentService.class);
    private final ExtensionGetter extensions = mock(ExtensionGetter.class);
    private final TagSettingService settings = mock(TagSettingService.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final ImageGenerationModel images = mock(ImageGenerationModel.class);
    private final LanguageModel texts = mock(LanguageModel.class);
    private final TaskRegistry tasks = new TaskRegistry();
    private final AnnotationConfigApplicationContext events = new AnnotationConfigApplicationContext();
    private final CoverGenerationService cover =
        new CoverGenerationService(client, contents, extensions, attachments, settings, tasks);
    private final SummaryGenerationService summary =
        new SummaryGenerationService(client, contents, extensions, settings, tasks);
    private final TagGenerationService tags =
        new TagGenerationService(client, contents, extensions, settings, tasks);

    private final Sinks.One<GenerateImageResult> image = Sinks.one();
    private final Sinks.One<GenerateTextResult> excerpt = Sinks.one();
    private final Sinks.One<GenerateTextResult> keywords = Sinks.one();
    private final AtomicInteger imageCount = new AtomicInteger();
    private final AtomicInteger summaryCount = new AtomicInteger();
    private final AtomicInteger tagCount = new AtomicInteger();
    private final AtomicInteger writes = new AtomicInteger();
    private final CountDownLatch coverWritten = new CountDownLatch(1);
    private Post post = new Post();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Metadata metadata = new Metadata();
        metadata.setName(NAME);
        post.setMetadata(metadata);
        post.setSpec(new Post.PostSpec());
        post.getSpec().setTitle("测试笔记");
        post.getSpec().setPublish(true);
        post.getSpec().setReleaseSnapshot("release-1");
        markPublished();

        when(client.fetch(Post.class, NAME)).thenAnswer(i -> Mono.just(post));
        when(client.update(any(Post.class))).thenAnswer(i -> Mono.fromSupplier(() -> {
            post = i.getArgument(0);
            writes.incrementAndGet();
            updated();
            if ("/upload/cover-ainotes.jpg".equals(post.getSpec().getCover())) {
                coverWritten.countDown();
            }
            return post;
        }));
        when(client.listAll(eq(Tag.class), any(), any())).thenReturn(Flux.empty());
        when(client.create(any(Tag.class))).thenAnswer(i -> Mono.just(i.<Tag>getArgument(0)));
        when(contents.getSpecifiedContent(eq(NAME), anyString())).thenAnswer(i ->
            Mono.just(ContentWrapper.builder().snapshotName(i.getArgument(1)).raw("正文").build()));

        TagSettings cfg = new TagSettings();
        cfg.setCoverEnabled(true);
        cfg.setSummaryEnabled(true);
        cfg.setPolicyName("local");
        cfg.setMaxTags(4);
        when(settings.getSettings()).thenReturn(Mono.just(cfg));
        AiModelService models = mock(AiModelService.class);
        when(extensions.getEnabledExtension(AiModelService.class)).thenReturn(Mono.just(models));
        when(models.imageGenerationModel()).thenReturn(Mono.just(images));
        when(models.languageModel()).thenReturn(Mono.just(texts));
        when(images.generateImage(any(GenerateImageRequest.class))).thenAnswer(i ->
            image.asMono().doOnSubscribe(s -> imageCount.incrementAndGet()));
        when(texts.generateText(any(GenerateTextRequest.class))).thenAnswer(i -> {
            GenerateTextRequest request = i.getArgument(0);
            return request.getSystem().contains("简介")
                ? excerpt.asMono().doOnSubscribe(s -> summaryCount.incrementAndGet())
                : keywords.asMono().doOnSubscribe(s -> tagCount.incrementAndGet());
        });
        Attachment attachment = new Attachment();
        attachment.setStatus(new Attachment.AttachmentStatus());
        attachment.getStatus().setPermalink("/upload/cover-ainotes.jpg");
        when(attachments.upload(eq("local"), isNull(), anyString(), any(Flux.class), any(MediaType.class)))
            .thenReturn(Mono.just(attachment));
        events.registerBean(PostPublishedListener.class, () -> new PostPublishedListener(tags, cover, summary));
        events.refresh();
    }

    @AfterEach
    void close() {
        tasks.shutdown();
        events.close();
    }

    private void markPublished() {
        post.getMetadata().setLabels(Map.of(Post.PUBLISHED_LABEL, "true"));
    }

    private void published() {
        events.publishEvent(new PostPublishedEvent(this, NAME));
    }

    private void updated() {
        events.publishEvent(new PostUpdatedEvent(this, NAME));
    }

    private WebTestClient admin() {
        AdminEndpoint endpoint = new AdminEndpoint(client, cover, summary, tags,
            contents, extensions, settings, tasks);
        return WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();
    }

    private void assertCalls(int covers, int summaries, int labels) {
        assertEquals(covers, imageCount.get(), "封面请求");
        assertEquals(summaries, summaryCount.get(), "简介请求");
        assertEquals(labels, tagCount.get(), "标签请求");
    }

    private GenerateImageResult png() {
        String data = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
        var file = new GeneratedFile();
        file.setBase64(data);
        file.setMediaType("image/png");
        return GenerateImageResult.builder().images(List.of(file)).build();
    }

    private GenerateTextResult text(String value) {
        return GenerateTextResult.builder().text(value).build();
    }

    private void fillByHand() {
        post.getSpec().setCover("/manual.jpg");
        post.getSpec().setTags(List.of("manual"));
        Post.Excerpt raw = new Post.Excerpt();
        raw.setRaw("手写摘要");
        post.getSpec().setExcerpt(raw);
    }

    @Test
    @SuppressWarnings("unchecked")
    void repeatedEventsAndSinglePostActionsOnlyGenerateOncePerMissingField() throws InterruptedException {
        updated();
        assertCalls(0, 0, 0);
        published();
        published();
        updated();
        var api = admin();
        api.post().uri("/backfill/" + NAME).exchange().expectStatus().isOk();
        api.post().uri("/backfill/tags/" + NAME).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.status").isEqualTo("skipped");
        assertCalls(1, 1, 1);

        keywords.tryEmitValue(text("Halo, halo"));
        excerpt.tryEmitValue(text("一篇简介"));
        updated();
        assertEquals(2, writes.get());
        assertEquals(1, post.getSpec().getTags().size());
        assertEquals("一篇简介", post.getSpec().getExcerpt().getRaw());
        assertCalls(1, 1, 1);

        image.tryEmitValue(png());
        assertTrue(coverWritten.await(5, TimeUnit.SECONDS));
        verify(attachments, times(1)).upload(eq("local"), isNull(), eq("cover-ainotes.jpg"),
            any(Flux.class), eq(MediaType.IMAGE_JPEG));
        assertEquals("/upload/cover-ainotes.jpg", post.getSpec().getCover());
        published();
        updated();
        assertCalls(1, 1, 1);
        assertEquals(3, writes.get());
        verify(images).generateImage(org.mockito.ArgumentMatchers.<GenerateImageRequest>argThat(
            req -> Integer.valueOf(0).equals(req.getMaxRetries())));
        verify(texts, times(2)).generateText(org.mockito.ArgumentMatchers.<GenerateTextRequest>argThat(
            req -> Integer.valueOf(0).equals(req.getMaxRetries())));
    }

    @Test
    void markdownDirectPublishWaitsForReleaseAndUploadsShortNameOnce() throws InterruptedException {
        var item = Notes.toItem("local", "ai.md", "ai.md", """
            ---
            title: Test
            slug: ai-notes
            ---
            # 正文
            """);
        when(client.listAll(eq(Post.class), any(), any())).thenReturn(Flux.empty());
        when(client.create(any(Post.class))).thenAnswer(i -> {
            post = i.getArgument(0);
            updated();
            return Mono.just(post);
        });
        when(client.create(any(Snapshot.class))).thenAnswer(i -> Mono.just(i.<Snapshot>getArgument(0)));
        var importer = new ImporterService(client, extensions, settings);
        var report = importer.importItems(List.of(item), ImporterService.Options.from(true, false, null, false))
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                new UsernamePasswordAuthenticationToken("editor", "", List.of())))
            .block(TIMEOUT);
        assertNotNull(report);
        assertEquals(Integer.valueOf(1), report.get("created"));
        assertEquals(NAME, post.getMetadata().getName());
        assertNotNull(post.getSpec().getReleaseSnapshot());
        assertCalls(0, 0, 0);
        markPublished();
        updated();
        published();
        image.tryEmitValue(png());
        assertTrue(coverWritten.await(5, TimeUnit.SECONDS));
        assertEquals("/upload/cover-ainotes.jpg", post.getSpec().getCover());
        assertCalls(1, 1, 1);
    }

    @Test
    void existingFieldsSkipAllModelsAndUpdatesEvenForSinglePost() {
        fillByHand();
        published();
        updated();
        var api = admin();
        api.post().uri("/backfill/" + NAME).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.dispatched").isEqualTo(0);
        api.post().uri("/backfill/tags/" + NAME).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.status").isEqualTo("skipped");
        assertCalls(0, 0, 0);
        assertEquals(0, writes.get());
        verifyNoInteractions(contents, extensions, attachments);
    }

    @Test
    void manualEditsWhileModelsRunWinAndAvoidAttachmentAndTagCreation() {
        published();
        fillByHand();
        keywords.tryEmitValue(text("自动标签"));
        excerpt.tryEmitValue(text("自动摘要"));
        image.tryEmitValue(png());
        assertEquals("/manual.jpg", post.getSpec().getCover());
        assertEquals("手写摘要", post.getSpec().getExcerpt().getRaw());
        assertEquals(List.of("manual"), post.getSpec().getTags());
        verifyNoInteractions(attachments);
        verify(client, never()).create(any(Tag.class));
        assertEquals(0, writes.get());
        assertCalls(1, 1, 1);
    }

    @Test
    void failedPublicationIsNotReplayedButManualBackfillCanRetry() {
        fillByHand();
        post.getSpec().setCover("");
        published();
        image.tryEmitError(new IOException("timeout"));
        updated();
        published();
        assertCalls(1, 0, 0);
        doReturn(Mono.just(png()).doOnSubscribe(s -> imageCount.incrementAndGet()))
            .when(images).generateImage(any(GenerateImageRequest.class));
        var result = cover.backfillOne(NAME).block(TIMEOUT);
        assertEquals("filled", result.get("status"));
        assertCalls(2, 0, 0);
        assertEquals(1, writes.get());
    }

    @Test
    void newReleaseCanGenerateAndOldResultCannotOverwriteIt() {
        fillByHand();
        post.getSpec().setExcerpt(null);
        published();
        post.getSpec().setReleaseSnapshot("release-2");
        excerpt.tryEmitValue(text("上一版的简介"));
        assertEquals(0, writes.get());
        doReturn(Mono.just(text("新版简介")).doOnSubscribe(s -> summaryCount.incrementAndGet()))
            .when(texts).generateText(any(GenerateTextRequest.class));
        published();
        assertCalls(0, 2, 0);
        assertEquals(1, writes.get());
        assertEquals("新版简介", post.getSpec().getExcerpt().getRaw());
    }

    @Test
    void optimisticConflictRechecksManualEditsWithoutRepeatingTheModel() {
        excerpt.tryEmitValue(text("自动摘要"));
        doAnswer(i -> {
            fillByHand();
            return Mono.error(new OptimisticLockingFailureException("conflict"));
        }).when(client).update(any(Post.class));
        var result = summary.backfillOne(NAME).block(TIMEOUT);
        assertEquals("skipped", result.get("status"));
        assertEquals("手写摘要", post.getSpec().getExcerpt().getRaw());
        verify(client, times(1)).update(any(Post.class));
        assertCalls(0, 1, 0);
    }

    @Test
    void draftsAndRecycledPostsDoNotCallTheModels() {
        post.getSpec().setPublish(false);
        published();
        post.getSpec().setPublish(true);
        post.getSpec().setDeleted(true);
        published();
        post.getSpec().setDeleted(false);
        post.getSpec().setReleaseSnapshot(null);
        published();
        assertCalls(0, 0, 0);
        assertEquals(0, writes.get());
    }

    @Test
    void cancellingBackfillReleasesTheField() {
        var task = summary.backfillOne(NAME).subscribe();
        assertEquals("skipped", summary.backfillOne(NAME).block(TIMEOUT).get("status"));
        task.dispose();
        excerpt.tryEmitValue(text("重试后成功"));
        assertEquals("filled", summary.backfillOne(NAME).block(TIMEOUT).get("status"));
        assertCalls(0, 2, 0);
    }

    @Test
    void singlePostFillsOnlyMissingSummaryAndSubsequentClickSkips() {
        fillByHand();
        post.getSpec().setExcerpt(null);
        var api = admin();
        api.post().uri("/backfill/" + NAME).exchange().expectStatus().isOk();
        api.post().uri("/backfill/" + NAME).exchange().expectStatus().isOk();
        excerpt.tryEmitValue(text("单篇补齐"));
        api.post().uri("/backfill/" + NAME).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.dispatched").isEqualTo(0);
        assertCalls(0, 1, 0);
        assertEquals(1, writes.get());
        assertEquals("单篇补齐", post.getSpec().getExcerpt().getRaw());
        assertEquals("/manual.jpg", post.getSpec().getCover());
    }

    @Test
    void unpublishingBeforeModelReturnsPreventsWriteback() {
        published();
        post.getSpec().setPublish(false);
        keywords.tryEmitValue(text("自动标签"));
        excerpt.tryEmitValue(text("自动摘要"));
        image.tryEmitValue(png());
        assertEquals(0, writes.get());
        verifyNoInteractions(attachments);
    }

    @Test
    void emptyModelOutputDoesNotWriteOrRetrigger() {
        keywords.tryEmitValue(text(" ,  "));
        excerpt.tryEmitValue(text("  "));
        image.tryEmitEmpty();
        published();
        updated();
        published();
        assertEquals(0, writes.get());
        verifyNoInteractions(attachments);
        verify(client, never()).create(any(Tag.class));
        assertCalls(1, 1, 1);
    }

    @Test
    void shutdownCancelsPendingResultsAndPreventsNewSubscriptions() {
        published();
        tasks.shutdown();
        keywords.tryEmitValue(text("标签"));
        excerpt.tryEmitValue(text("简介"));
        image.tryEmitValue(png());
        post.getSpec().setReleaseSnapshot("release-2");
        published();
        assertEquals(0, writes.get());
        verifyNoInteractions(attachments);
        assertCalls(1, 1, 1);
    }

    @Test
    void filenamesUseTheCleanedLengthAndActualMediaType() {
        assertEquals("cover-ainotes.jpg", CoverGenerationService.buildFilename(NAME, MediaType.IMAGE_JPEG));
        assertEquals("cover-x.png", CoverGenerationService.buildFilename("x", MediaType.IMAGE_PNG));
        assertEquals("cover-ab.gif", CoverGenerationService.buildFilename("a---b", MediaType.IMAGE_GIF));
        assertEquals("cover-12345678.webp", CoverGenerationService.buildFilename(
            "12-34-56789", MediaType.parseMediaType("image/webp")));
        for (String name : new String[] {null, "", "---", "  "}) {
            assertEquals("cover-cover.png", CoverGenerationService.buildFilename(name, MediaType.IMAGE_PNG));
        }
    }
}
