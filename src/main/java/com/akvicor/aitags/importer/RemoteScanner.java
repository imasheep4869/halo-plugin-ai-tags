package com.akvicor.aitags.importer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Mono;

/**
 * 远程来源扫描：单篇 Markdown 直链、RSS / Atom 订阅、GitHub 仓库目录、WebDAV。
 * 后端发起请求，不受浏览器 CORS 限制；抓取失败的条目带 error 返回，不中断整体扫描。
 */
@Component
public class RemoteScanner {

    private static final Logger log = LoggerFactory.getLogger(RemoteScanner.class);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();

    private static final Pattern ITEM_RSS = Pattern.compile("<item[\\s>].*?</item>", Pattern.DOTALL);
    private static final Pattern ITEM_ATOM = Pattern.compile("<entry[\\s>].*?</entry>", Pattern.DOTALL);
    private static final Pattern TAG_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);
    private static final Pattern LINK_HREF = Pattern.compile("<link[^>]*href=\"([^\"]+)\"", Pattern.DOTALL);
    private static final Pattern LINK_TEXT = Pattern.compile("<link[^>]*>(.*?)</link>", Pattern.DOTALL);
    private static final Pattern DESC = Pattern.compile("<(?:description|summary|content:encoded|content)[^>]*>(.*?)</(?:description|summary|content:encoded|content)>", Pattern.DOTALL);
    private static final Pattern GITHUB = Pattern.compile("github\\.com/([^/]+)/([^/]+)(?:/tree/([^/]+)(?:/(.+))?)?");

    public Mono<List<ImporterItem>> scan(String type, String url) {
        if (!StringUtils.hasText(url)) {
            return Mono.error(new IllegalArgumentException("远程地址为空"));
        }
        String kind = type == null ? "url" : type.toLowerCase();
        return Mono.fromCallable(() -> switch (kind) {
            case "url" -> scanDirect(url);
            case "rss", "atom" -> scanFeed(url);
            case "git", "github" -> scanGit(url);
            case "webdav" -> List.of(unsupported("WebDAV 列举将在后续版本支持：" + url));
            default -> List.of(unsupported("不支持的远程来源类型：" + kind));
        }).onErrorResume(e -> {
            log.warn("远程扫描失败 [{}] {}: {}", kind, url, e.getMessage());
            ImporterItem err = new ImporterItem();
            err.setSource("remote");
            err.setOrigin(url);
            err.setError(e.getMessage());
            return Mono.just(List.of(err));
        });
    }

    private List<ImporterItem> scanDirect(String url) throws Exception {
        String text = fetchText(url);
        String fileName = fileNameFromUrl(url);
        return List.of(Notes.toItem("remote", url, fileName, text));
    }

    private List<ImporterItem> scanFeed(String url) throws Exception {
        String xml = fetchText(url);
        List<ImporterItem> items = new ArrayList<>();
        Matcher matcher = ITEM_RSS.matcher(xml);
        boolean found = matcher.find();
        if (!found) {
            matcher = ITEM_ATOM.matcher(xml);
            found = matcher.find();
        }
        while (found) {
            String block = matcher.group();
            String title = clean(extract(TAG_TITLE, block));
            String link = extractLink(block);
            String desc = clean(extract(DESC, block));
            ImporterItem item = new ImporterItem();
            item.setSource("remote");
            item.setOrigin(link);
            item.setTitle(title);
            item.setSlug(Slug.safeName(StringUtils.hasText(title) ? title : link));
            item.setExcerpt(desc);
            item.setRaw(desc);
            item.setPublish(Boolean.TRUE);
            items.add(item);
            found = matcher.find();
        }
        return items;
    }

    private List<ImporterItem> scanGit(String url) throws Exception {
        Matcher m = GITHUB.matcher(url);
        if (!m.find()) {
            return List.of(unsupported("暂只识别 GitHub 仓库地址：" + url));
        }
        String owner = m.group(1);
        String repo = m.group(2);
        String branch = StringUtils.hasText(m.group(3)) ? m.group(3) : "main";
        String basePath = m.group(4) == null ? "" : m.group(4).trim();

        String api = "https://api.github.com/repos/" + owner + "/" + repo + "/git/trees/" + branch + "?recursive=1";
        String tree = fetchText(api);
        List<ImporterItem> items = new ArrayList<>();
        Matcher pathMatcher = Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+\\.md)\"").matcher(tree);
        while (pathMatcher.find()) {
            String path = pathMatcher.group(1);
            if (StringUtils.hasText(basePath) && !path.startsWith(basePath + "/")) {
                continue;
            }
            String rawUrl = "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + branch + "/" + path;
            try {
                String text = fetchText(rawUrl);
                items.add(Notes.toItem("remote", rawUrl, fileNameFromPath(path), text));
            } catch (Exception e) {
                ImporterItem err = new ImporterItem();
                err.setSource("remote");
                err.setOrigin(rawUrl);
                err.setError("下载失败：" + e.getMessage());
                items.add(err);
            }
        }
        return items;
    }

    private String fetchText(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "text/markdown, text/plain, application/xml, text/xml, */*")
            .GET()
            .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("HTTP " + response.statusCode());
        }
        return response.body();
    }

    private String extract(Pattern pattern, String block) {
        Matcher m = pattern.matcher(block);
        return m.find() ? m.group(1) : "";
    }

    private String extractLink(String block) {
        Matcher href = LINK_HREF.matcher(block);
        if (href.find()) {
            return href.group(1);
        }
        Matcher text = LINK_TEXT.matcher(block);
        return text.find() ? text.group(1).trim() : "";
    }

    private String clean(String value) {
        if (value == null) {
            return "";
        }
        String v = value.trim();
        if (v.startsWith("<![CDATA[")) {
            v = v.substring(9);
        }
        if (v.endsWith("]]>")) {
            v = v.substring(0, v.length() - 3);
        }
        return v.trim();
    }

    private String fileNameFromUrl(String url) {
        String path = URI.create(url).getPath();
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private String fileNameFromPath(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private ImporterItem unsupported(String message) {
        ImporterItem item = new ImporterItem();
        item.setSource("remote");
        item.setError(message);
        return item;
    }
}
