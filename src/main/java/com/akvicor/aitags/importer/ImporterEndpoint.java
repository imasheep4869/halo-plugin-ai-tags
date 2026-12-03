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
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * Markdown 导入后台接口：本地文件预览、服务器目录扫描、远程来源扫描、批量导入。
 */
@Component
public class ImporterEndpoint implements CustomEndpoint {

    private static final Logger log = LoggerFactory.getLogger(ImporterEndpoint.class);

    private final RemoteScanner remoteScanner;
    private final ImporterService importerService;

    public ImporterEndpoint(RemoteScanner remoteScanner, ImporterService importerService) {
        this.remoteScanner = remoteScanner;
        this.importerService = importerService;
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

    /** 扫描服务器上给定目录下的 .md 文件。 */
    private Mono<ServerResponse> scanDir(ServerRequest request) {
        return request.bodyToMono(Map.class)
            .flatMap(body -> {
                String dir = body == null ? "" : str(body.get("dir"));
                if (!StringUtils.hasText(dir)) {
                    return ServerResponse.badRequest().bodyValue(Map.of("message", "目录路径为空"));
                }
                List<ImporterItem> items = scanDirectory(dir);
                return ServerResponse.ok().bodyValue(Map.of("items", items));
            })
            .onErrorResume(e -> ServerResponse.badRequest().bodyValue(Map.of("message", e.getMessage())));
    }

    private List<ImporterItem> scanDirectory(String dir) {
        List<ImporterItem> items = new ArrayList<>();
        Path root = Paths.get(dir);
        if (!Files.isDirectory(root)) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(dir);
            err.setError("目录不存在或不可读：" + dir);
            items.add(err);
            return items;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                .filter(p -> isMarkdown(p.getFileName().toString()))
                .filter(this::notHidden)
                .forEach(p -> {
                    try {
                        String text = Files.readString(p, StandardCharsets.UTF_8);
                        String rel = root.relativize(p).toString();
                        items.add(Notes.toItem("dir", rel, p.getFileName().toString(), text));
                    } catch (IOException e) {
                        ImporterItem err = new ImporterItem();
                        err.setSource("dir");
                        err.setOrigin(p.toString());
                        err.setError("读取失败：" + e.getMessage());
                        items.add(err);
                    }
                });
        } catch (IOException e) {
            ImporterItem err = new ImporterItem();
            err.setSource("dir");
            err.setOrigin(dir);
            err.setError("遍历目录失败：" + e.getMessage());
            items.add(err);
        }
        return items;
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
