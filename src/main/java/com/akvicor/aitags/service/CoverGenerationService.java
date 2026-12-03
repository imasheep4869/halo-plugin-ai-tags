package com.akvicor.aitags.service;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;

import net.coobird.thumbnailator.Thumbnails;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.image.GenerateImageRequest;
import run.halo.aifoundation.image.GenerateImageResult;
import run.halo.aifoundation.image.ImageGenerationModel;
import run.halo.aifoundation.media.GeneratedFile;
import run.halo.app.content.ContentWrapper;
import run.halo.app.content.PostContentService;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.core.extension.content.Post;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.setting.TagSettings;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 文章发布后，仅在尚未设置封面时，调用 AI Foundation 图片模型生成封面，
 * 上传到附件库并回写文章 cover；已有封面保持不变，不覆盖人工选择的图。
 */
@Component
public class CoverGenerationService {

    private static final Logger log = LoggerFactory.getLogger(CoverGenerationService.class);

    private static final int MAX_BODY_LENGTH = 800;

    /** 封面压缩后的最大宽度，等比缩放，不放大已小于该尺寸的图。 */
    private static final int COVER_MAX_WIDTH = 1280;

    /** 压缩输出 JPEG 质量。 */
    private static final float COVER_QUALITY = 0.82f;

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private final ReactiveExtensionClient client;
    private final PostContentService postContentService;
    private final ExtensionGetter extensionGetter;
    private final AttachmentService attachmentService;
    private final TagSettingService settingService;

    public CoverGenerationService(ReactiveExtensionClient client,
                                  PostContentService postContentService,
                                  ExtensionGetter extensionGetter,
                                  AttachmentService attachmentService,
                                  TagSettingService settingService) {
        this.client = client;
        this.postContentService = postContentService;
        this.extensionGetter = extensionGetter;
        this.attachmentService = attachmentService;
        this.settingService = settingService;
    }

    /**
     * 文章发布后异步触发，不阻塞发布流程。
     */
    public void onPublished(String postName) {
        backfillOne(postName).subscribe(
            ok -> log.info("文章 [{}] 封面处理完成：{}", postName, ok.get("status")),
            err -> log.error("文章 [{}] 封面生成失败", postName, err)
        );
    }

    /**
     * 手动补齐单篇封面，返回补齐状态与原因：filled / skipped / failed。
     * 供后台批量报告端点复用。
     */
    public Mono<Map<String, Object>> backfillOne(String postName) {
        return Mono.zip(
                client.fetch(Post.class, postName),
                loadContent(postName),
                settingService.getSettings()
            )
            .flatMap(tuple -> evaluate(tuple.getT1(), tuple.getT2(), tuple.getT3()))
            .onErrorResume(e -> {
                log.warn("文章 [{}] 封面补齐失败：{}", postName, e.getMessage());
                return Mono.just(fail(e.getMessage()));
            });
    }

    private Mono<Map<String, Object>> evaluate(Post post, ContentWrapper wrapper, TagSettings settings) {
        if (post == null || post.getSpec() == null || Boolean.TRUE.equals(post.getSpec().getDeleted())) {
            return Mono.just(skip("文章不存在或已删除"));
        }
        if (!Boolean.TRUE.equals(settings.getCoverEnabled())) {
            return Mono.just(skip("封面生成未开启"));
        }
        if (StringUtils.hasText(post.getSpec().getCover())) {
            return Mono.just(skip("已有封面，保持不动"));
        }
        if (!StringUtils.hasText(settings.getPolicyName())) {
            return Mono.just(skip("未配置封面存储策略"));
        }

        String title = post.getSpec().getTitle();
        String body = extractBody(wrapper);
        if (!StringUtils.hasText(title) && !StringUtils.hasText(body)) {
            return Mono.just(skip("无标题与正文"));
        }

        String prompt = buildPrompt(title, body, settings);
        return resolveImageModel(settings)
            .flatMap(model -> ModelRetry.withRetry(model.generateImage(buildImageRequest(prompt, settings))))
            .flatMap(this::firstImage)
            .flatMap(file -> upload(file, post, settings))
            .flatMap(attachment -> writeCover(post.getMetadata().getName(), attachment))
            .then(Mono.just(filled("已生成封面")));
    }

    private Map<String, Object> status(String status, String message) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("status", status);
        d.put("message", message);
        return d;
    }

    private Map<String, Object> skip(String message) {
        return status("skipped", message);
    }

    private Map<String, Object> filled(String message) {
        return status("filled", message);
    }

    private Map<String, Object> fail(String message) {
        return status("failed", message);
    }

    private Mono<ContentWrapper> loadContent(String postName) {
        return postContentService.getReleaseContent(postName)
            .onErrorResume(e -> {
                log.debug("读取发布正文失败，退回草稿正文：{}", e.getMessage());
                return postContentService.getHeadContent(postName);
            })
            .onErrorResume(e -> {
                log.warn("读取文章正文失败：{}", e.getMessage());
                return Mono.empty();
            });
    }

    private String extractBody(ContentWrapper wrapper) {
        if (wrapper == null) {
            return "";
        }
        String raw = wrapper.getRaw();
        if (!StringUtils.hasText(raw)) {
            raw = wrapper.getContent();
        }
        if (raw == null) {
            return "";
        }
        return raw.length() > MAX_BODY_LENGTH ? raw.substring(0, MAX_BODY_LENGTH) : raw;
    }

    private String buildPrompt(String title, String body, TagSettings settings) {
        String template = settings.getCoverPrompt() == null ? "" : settings.getCoverPrompt();
        String prompt = template.replace("{title}", StringUtils.hasText(title) ? title.trim() : "");
        if (StringUtils.hasText(body)) {
            prompt = prompt + "\n正文要点：" + body.trim();
        }
        return prompt;
    }

    private GenerateImageRequest buildImageRequest(String prompt, TagSettings settings) {
        return GenerateImageRequest.builder()
            .prompt(prompt)
            .aspectRatio(settings.getAspectRatio())
            .n(1)
            .build();
    }

    private Mono<ImageGenerationModel> resolveImageModel(TagSettings settings) {
        return extensionGetter.getEnabledExtension(AiModelService.class)
            .flatMap(service -> {
                String modelName = settings.getImageModelName();
                return StringUtils.hasText(modelName)
                    ? service.imageGenerationModel(modelName)
                    : service.imageGenerationModel();
            });
    }

    private Mono<GeneratedFile> firstImage(GenerateImageResult result) {
        if (result == null) {
            return Mono.error(new IllegalStateException("图片模型未返回结果"));
        }
        List<GeneratedFile> images = result.getImages();
        if (images == null || images.isEmpty()) {
            return Mono.error(new IllegalStateException("图片模型未返回图片"));
        }
        return Mono.just(images.get(0));
    }

    private Mono<Attachment> upload(GeneratedFile file, Post post, TagSettings settings) {
        String policyName = settings.getPolicyName();
        String groupName = StringUtils.hasText(settings.getGroupName()) ? settings.getGroupName() : null;

        Mono<byte[]> bytesMono;
        if (file.isUrl() && StringUtils.hasText(file.getUrl())) {
            // uploadFromUrl 受远程主机白名单限制，这里先下载为字节，再走字节上传
            bytesMono = Mono.fromCallable(() -> downloadBytes(URI.create(file.getUrl())));
        } else if (file.isBase64() && StringUtils.hasText(file.getBase64())) {
            bytesMono = Mono.fromCallable(() -> decodeBase64(file.getBase64()));
        } else {
            return Mono.error(new IllegalStateException("生成的图片既不是 URL 也不是 Base64"));
        }

        DataBufferFactory factory = new DefaultDataBufferFactory();
        Authentication authentication = buildAuthentication(post.getSpec() == null ? null : post.getSpec().getOwner());
        return bytesMono
            .map(this::compressCover)
            .flatMap(cover -> {
                MediaType mediaType = cover.convertedJpeg()
                    ? MediaType.IMAGE_JPEG
                    : resolveMediaType(file.getMediaType());
                String filename = buildFilename(post.getMetadata().getName(), mediaType);
                DataBuffer buffer = factory.wrap(cover.bytes());
                return attachmentService.upload(policyName, groupName, filename,
                    Flux.just(buffer), mediaType);
            })
            // 事件异步线程没有请求安全上下文，附件上传需要当前用户作为 owner，这里以文章作者身份注入
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
    }

    /**
     * 封面压缩结果：压缩成功则已转为 JPEG；失败则回退原始字节并保留原类型。
     */
    private record CompressedCover(byte[] bytes, boolean convertedJpeg) {
    }

    private CompressedCover compressCover(byte[] original) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
            if (src == null) {
                return new CompressedCover(original, false);
            }
            BufferedImage base = flattenWhiteIfNeeded(src);
            int width = Math.min(base.getWidth(), COVER_MAX_WIDTH);
            int height = Math.max(1, (int) Math.round(base.getHeight() * (double) width / base.getWidth()));
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thumbnails.of(base)
                .size(width, height)
                .keepAspectRatio(true)
                .outputFormat("JPEG")
                .outputQuality(COVER_QUALITY)
                .toOutputStream(bos);
            return new CompressedCover(bos.toByteArray(), true);
        } catch (IOException | RuntimeException e) {
            log.warn("封面压缩失败，回退原图：{}", e.getMessage());
            return new CompressedCover(original, false);
        }
    }

    /** 带透明通道的图先铺白底，避免转 JPEG 后透明区域变黑。 */
    private BufferedImage flattenWhiteIfNeeded(BufferedImage src) {
        if (!src.getColorModel().hasAlpha()) {
            return src;
        }
        BufferedImage flat = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = flat.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, src.getWidth(), src.getHeight());
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return flat;
    }

    private Authentication buildAuthentication(String owner) {
        String name = StringUtils.hasText(owner) ? owner : "system";
        return new UsernamePasswordAuthenticationToken(name, "",
            List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private byte[] downloadBytes(URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(20))
            .GET()
            .build();
        HttpResponse<byte[]> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("下载封面图失败，HTTP " + response.statusCode());
        }
        return response.body();
    }

    private Mono<Void> writeCover(String postName, Attachment attachment) {
        String permalink = attachment.getStatus() == null ? null : attachment.getStatus().getPermalink();
        Mono<String> permalinkMono = StringUtils.hasText(permalink)
            ? Mono.just(permalink)
            : attachmentService.getPermalink(attachment).map(URI::toString);

        return permalinkMono
            .flatMap(url -> client.fetch(Post.class, postName)
                .flatMap(latest -> {
                    latest.getSpec().setCover(url);
                    return client.update(latest);
                }))
            .retryWhen(Retry.backoff(2, Duration.ofMillis(200))
                .filter(OptimisticLockingFailureException.class::isInstance))
            .then();
    }

    private MediaType resolveMediaType(String mediaType) {
        if (StringUtils.hasText(mediaType)) {
            try {
                return MediaType.parseMediaType(mediaType);
            } catch (Exception ignored) {
                // 回落默认类型
            }
        }
        return MediaType.IMAGE_PNG;
    }

    private String buildFilename(String postName, MediaType mediaType) {
        String suffix = "png";
        String subtype = mediaType.getSubtype();
        if ("jpeg".equalsIgnoreCase(subtype) || "jpg".equalsIgnoreCase(subtype)) {
            suffix = "jpg";
        } else if ("webp".equalsIgnoreCase(subtype)) {
            suffix = "webp";
        } else if ("gif".equalsIgnoreCase(subtype)) {
            suffix = "gif";
        }
        String shortName = postName == null ? "cover" : postName.replace("-", "").substring(0, Math.min(8, postName.length()));
        return "cover-" + shortName + "." + suffix;
    }

    private byte[] decodeBase64(String base64) {
        String value = base64.trim();
        int comma = value.indexOf(',');
        if (comma >= 0) {
            value = value.substring(comma + 1);
        }
        return Base64.getDecoder().decode(value);
    }
}
