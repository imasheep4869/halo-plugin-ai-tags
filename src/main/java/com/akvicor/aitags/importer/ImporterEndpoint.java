package com.akvicor.aitags.importer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

import com.akvicor.aitags.setting.TagSettingService;

/**
 * Markdown 导入后台接口：本地文件预览、服务器目录扫描、远程来源扫描、批量导入。
 */
@Component
public class ImporterEndpoint implements CustomEndpoint {

    private static final Logger log = LoggerFactory.getLogger(ImporterEndpoint.class);

    /** 单次目录扫描允许收录的 Markdown 文件数上限。 */
    private static final int MAX_FILES = 200;

    /** 单个 Markdown 文件读取大小上限（1 MB）。 */
    private static final long MAX_FILE_BYTES = 1024L * 1024;

    /** 目录递归最大深度。 */
    private static final int MAX_DEPTH = 10;

    private final RemoteScanner remoteScanner;
    private final ImporterService importerService;
    private final TagSettingService settingService;

    public ImporterEndpoint(RemoteScanner remoteScanner, ImporterService importerService,
        TagSettingService settingService) {
        this.remoteScanner = remoteScanner;
        this.importerService = importerService;
        this.settingService = settingService;
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.aitags.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route(RequestPredicates.POST("/importer/preview-local"), this::previewLocal)
            .and(RouterFunctions.route(RequestPredicates.POST("/importer/scan-dir"), this::scanDir))
            .and(RouterFunctions.route(RequestPredicates.POST("/importer/scan-remote"), this::scanRemote))
            .and(RouterFunctions.route(RequestPredicates.POST("/importer/import"), this::importItems))
            .and(RouterFunctions.route(RequestPredicates.GET("/importer/categories"), this::listCategories));
    }

    /** 浏览器选中本地 .md 文件后回传文本，后端解析为待选清单（不写入站点）。 */
    private Mono<ServerResponse> previewLocal(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .flatMap(body -> {
                List<ImporterItem> items = new ArrayList<>();
                Object files = body == null ? null : body.get("files");
                if (files instanceof List<?> list) {
                    log.info("[importer] preview-local 收到文件数: {}", list.size());
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> map) {
                            String name = str(map.get("name"));
                            if (!isMarkdown(name)) {
                                continue;
                            }
                            String path = StringUtils.hasText(str(map.get("path"))) ? str(map.get("path")) : name;
                            String content = str(map.get("content"));
                            items.add(Notes.toItem("local", path, name, content));
                        }
                    }
                    log.info("[importer] preview-local 保留 Markdown 数: {}", items.size());
                } else {
                    log.info("[importer] preview-local 未收到 files 列表");
                }
                return ServerResponse.ok().bodyValue(Map.of("items", items));
            })
            .onErrorResume(e -> ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    /**
     * 扫描服务器目录下的 .md 文件。仅允许访问配置的笔记根目录之内；
     * 阻塞文件 I/O 安排在 boundedElastic，不占用 WebFlux 请求线程。
     */
    private Mono<ServerResponse> scanDir(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .flatMap(body -> {
                String sub = body == null ? "" : str(body.get("dir")).trim();
                return settingService.getSettings()
                    .flatMap(settings -> {
                        String rootCfg = settings.getNotesRootDir();
                        if (!StringUtils.hasText(rootCfg)) {
                            return ServerResponse.badRequest()
                                .bodyValue(Map.of("message", "未配置笔记根目录，服务器目录扫描已禁用"));
                        }
                        return Mono.fromCallable(() -> scanDirectory(rootCfg.trim(), sub))
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMap(items -> ServerResponse.ok().bodyValue(Map.of("items", items)));
                    });
            })
            .onErrorResume(e -> ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    List<ImporterItem> scanDirectory(String rootCfg, String sub) {
        List<ImporterItem> items = new ArrayList<>();
        Path configured = Paths.get(rootCfg);
        if (!configured.isAbsolute()) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(sub);
            err.setError("笔记根目录必须是服务器上的绝对路径");
            items.add(err);
            return items;
        }
        Path root = configured.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(rootCfg);
            err.setError("笔记根目录不存在或不可读：" + root);
            items.add(err);
            return items;
        }
        if (Files.isSymbolicLink(root)) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(rootCfg);
            err.setError("禁止通过符号链接访问根目录");
            items.add(err);
            return items;
        }
        final Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException e) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(rootCfg);
            err.setError("解析笔记根目录真实路径失败：" + e.getMessage());
            items.add(err);
            return items;
        }

        Path target = StringUtils.hasText(sub) ? root.resolve(sub).normalize() : root;

        if (!target.startsWith(root) || hasSymlinkSegment(root, target)) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(sub);
            err.setError("路径超出允许的笔记根目录或包含符号链接");
            items.add(err);
            return items;
        }
        if (!Files.isDirectory(target)) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(sub);
            err.setError("目录不存在或不可读：" + target);
            items.add(err);
            return items;
        }
        try {
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                ImporterItem err = new ImporterItem();
                err.setSource("dir");
                err.setOrigin(sub);
                err.setError("目标真实路径超出允许的笔记根目录");
                items.add(err);
                return items;
            }
        } catch (IOException e) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(sub);
            err.setError("解析目标目录真实路径失败：" + e.getMessage());
            items.add(err);
            return items;
        }

        int[] count = {0};
        try (Stream<Path> walk = Files.walk(target, MAX_DEPTH)) {
            walk.filter(Files::isRegularFile)
                .filter(p -> !hasSymlinkSegment(root, p))
                .filter(p -> isInsideRealRoot(p, realRoot))
                .filter(p -> isMarkdown(p.getFileName().toString()))
                .filter(this::notHidden)
                .limit(MAX_FILES)
                .forEach(p -> {
                    try {
                        long size = Files.size(p);
                        if (size > MAX_FILE_BYTES) {
                            ImporterItem err = new ImporterItem();
                            err.setSource("dir");
                            err.setOrigin(root.relativize(p).toString());
                            err.setError("文件超过大小上限 " + MAX_FILE_BYTES + " 字节，已跳过");
                            items.add(err);
                            return;
                        }
                        String text = Files.readString(p, StandardCharsets.UTF_8);
                        String rel = root.relativize(p).toString();
                        items.add(Notes.toItem("dir", rel, p.getFileName().toString(), text));
                        count[0]++;
                    } catch (IOException e) {
                        ImporterItem err = new ImporterItem();
                        err.setSource("dir");
                        err.setOrigin(root.relativize(p).toString());
                        err.setError("读取失败：" + e.getMessage());
                        items.add(err);
                    }
                });
        } catch (IOException e) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(sub);
            err.setError("遍历目录失败：" + e.getMessage());
            items.add(err);
        }
        if (count[0] >= MAX_FILES) {
            ImporterItem note = new ImporterItem();
            note.setSource("dir");
            note.setError("已达到单次扫描文件数上限 " + MAX_FILES + "，其余文件未收录");
            items.add(note);
        }
        return items;
    }

    /** 检查从 root 到 path 的每一级目录与最终路径本身是否包含符号链接。 */
    private static boolean hasSymlinkSegment(Path root, Path path) {
        if (!path.startsWith(root)) {
            return true;
        }
        if (Files.isSymbolicLink(root)) {
            return true;
        }
        Path current = root;
        for (Path part : root.relativize(path)) {
            if (part.toString().isEmpty()) {
                continue;
            }
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }

    /** 校验解析符号链接后的真实路径仍严格位于真实根目录之内。 */
    private static boolean isInsideRealRoot(Path path, Path realRoot) {
        try {
            return path.toRealPath().startsWith(realRoot);
        } catch (IOException e) {
            return false;
        }
    }

    private boolean isMarkdown(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".md") || lower.endsWith(".markdown");
    }

    private boolean notHidden(Path p) {
        for (Path part : p) {
            if (part.toString().startsWith(".")) {
                return false;
            }
        }
        return true;
    }

    private Mono<ServerResponse> scanRemote(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .flatMap(body -> {
                String type = body == null ? "url" : str(body.get("type"));
                String url = body == null ? "" : str(body.get("url"));
                return remoteScanner.scan(type, url)
                    .flatMap(items -> ServerResponse.ok().bodyValue(Map.of("items", items)));
            })
            .onErrorResume(e -> ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    @SuppressWarnings("unchecked")
    private Mono<ServerResponse> importItems(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .flatMap(body -> {
                List<ImporterItem> items = new ArrayList<>();
                Object rawItems = body == null ? null : body.get("items");
                if (rawItems instanceof List<?> list) {
                    for (Object o : list) {
                        items.add(toItem((Map<String, Object>) o));
                    }
                }
                Boolean publish = body == null ? Boolean.TRUE : (Boolean) body.get("publish");
                Boolean updateExisting = body == null ? Boolean.FALSE : (Boolean) body.get("updateExisting");
                String defaultCategory = body == null ? null : str(body.get("defaultCategory"));
                Boolean autoCategorize = body == null ? Boolean.TRUE : (Boolean) body.get("autoCategorize");
                ImporterService.Options options = ImporterService.Options.from(
                    publish, updateExisting, defaultCategory, autoCategorize);
                return importerService.importItems(items, options)
                    .flatMap(report -> ServerResponse.ok().bodyValue(report));
            })
            .onErrorResume(e -> ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    /** 列出站点现有分类，供前端下拉选择。 */
    private Mono<ServerResponse> listCategories(ServerRequest request) {
        return importerService.listCategories()
            .flatMap(list -> ServerResponse.ok().bodyValue(Map.of("categories", list)));
    }

    private ImporterItem toItem(Map<String, Object> map) {
        ImporterItem item = new ImporterItem();
        item.setTitle(str(map.get("title")));
        item.setSlug(str(map.get("slug")));
        item.setRaw(str(map.get("raw")));
        item.setContent(str(map.get("content")));
        item.setCover(str(map.get("cover")));
        item.setExcerpt(str(map.get("excerpt")));
        item.setOrigin(str(map.get("origin")));
        item.setSource(str(map.get("source")));
        item.setCategories(toStringList(map.get("categories")));
        item.setTags(toStringList(map.get("tags")));
        Object publish = map.get("publish");
        item.setPublish(publish == null || Boolean.TRUE.equals(publish));
        return item;
    }

    @SuppressWarnings("unchecked")
    private List<String> toStringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && StringUtils.hasText(String.valueOf(o))) {
                    out.add(String.valueOf(o).trim());
                }
            }
        }
        return out;
    }

    private String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
