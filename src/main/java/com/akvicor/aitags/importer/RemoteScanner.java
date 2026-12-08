package com.akvicor.aitags.importer;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import com.akvicor.aitags.security.SafeHttp;

/**
 * 远程来源扫描：单篇 Markdown 直链、RSS / Atom 订阅、GitHub 仓库目录。
 *
 * <p>出站请求统一走 {@link SafeHttp}：协议与目标地址校验、手动重定向跟随并逐跳校验、
 * 响应大小与超时限制；网络读取为异步非阻塞。抓取失败的条目带 error 返回，不中断整体扫描。</p>
 */
@Component
public class RemoteScanner {

    private static final Logger log = LoggerFactory.getLogger(RemoteScanner.class);

    /** 单个文本响应的最大字节数（2 MB）。 */
    private static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;

    /** GitHub 仓库逐篇抓取的并发上限。 */
    private static final int GIT_FETCH_CONCURRENCY = 2;

    private static final Pattern ITEM_RSS = Pattern.compile("<item[\\s>].*?</item>", Pattern.DOTALL);
    private static final Pattern ITEM_ATOM = Pattern.compile("<entry[\\s>].*?</entry>", Pattern.DOTALL);
    private static final Pattern TAG_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);
    private static final Pattern LINK_HREF = Pattern.compile("<link[^>]*href=\"([^\"]+)\"", Pattern.DOTALL);
    private static final Pattern LINK_TEXT = Pattern.compile("<link[^>]*>(.*?)</link>", Pattern.DOTALL);
    private static final Pattern DESC = Pattern.compile("<(?:description|summary|content:encoded|content)[^>]*>(.*?)</(?:description|summary|content:encoded|content)>", Pattern.DOTALL);
    private static final Pattern GITHUB = Pattern.compile("github\\.com/([^/]+)/([^/]+)(?:/tree/([^/]+)(?:/(.+))?)?");
    private static final Pattern GIT_PATH = Pattern.compile("\"path\"\\s*:\\s*\"([^\"]+\\.md)\"");

    public Mono<List<ImporterItem>> scan(String type, String url) {
        if (!StringUtils.hasText(url)) {
            return Mono.error(new IllegalArgumentException("远程地址为空"));
        }
        String kind = type == null ? "url" : type.toLowerCase();
        Mono<List<ImporterItem>> scanned = switch (kind) {
            case "url" -> scanDirect(url);
            case "rss", "atom" -> scanFeed(url);
            case "git", "github" -> scanGit(url);
            case "webdav" -> Mono.just(List.of(unsupported("WebDAV 列举将在后续版本支持：" + url)));
            default -> Mono.just(List.of(unsupported("不支持的远程来源类型：" + kind)));
        };
        return scanned.onErrorResume(e -> {
            log.warn("远程扫描失败 [{}] {}: {}", kind, url, e.getMessage());
            ImporterItem err = new ImporterItem();
            err.setSource("remote");
            err.setOrigin(url);
            err.setError(e.getMessage());
            return Mono.just(List.of(err));
        });
    }

    private Mono<List<ImporterItem>> scanDirect(String url) {
        return SafeHttp.fetchText(url, MAX_TEXT_BYTES)
            .map(text -> List.of(Notes.toItem("remote", url, fileNameFromUrl(url), text)));
    }

    private Mono<List<ImporterItem>> scanFeed(String url) {
        return SafeHttp.fetchText(url, MAX_TEXT_BYTES)
            .map(this::parseFeed);
    }

    private List<ImporterItem> parseFeed(String xml) {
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

    private Mono<List<ImporterItem>> scanGit(String url) {
        Matcher m = GITHUB.matcher(url);
        if (!m.find()) {
            return Mono.just(List.of(unsupported("暂只识别 GitHub 仓库地址：" + url)));
        }
        String owner = m.group(1);
        String repo = m.group(2);
        String branch = StringUtils.hasText(m.group(3)) ? m.group(3) : "main";
        String basePath = m.group(4) == null ? "" : m.group(4).trim();

        String api = "https://api.github.com/repos/" + owner + "/" + repo + "/git/trees/" + branch + "?recursive=1";
        return SafeHttp.fetchText(api, MAX_TEXT_BYTES)
            .flatMap(tree -> {
                List<String> paths = new ArrayList<>();
                Matcher pathMatcher = GIT_PATH.matcher(tree);
                while (pathMatcher.find()) {
                    String path = pathMatcher.group(1);
                    if (StringUtils.hasText(basePath) && !path.startsWith(basePath + "/")) {
                        continue;
                    }
                    paths.add(path);
                }
                return Flux.fromIterable(paths)
                    .flatMap(path -> fetchGitItem(owner, repo, branch, path), GIT_FETCH_CONCURRENCY)
                    .collectList();
            });
    }

    private Mono<ImporterItem> fetchGitItem(String owner, String repo, String branch, String path) {
        String rawUrl = "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + branch + "/" + path;
        return SafeHttp.fetchText(rawUrl, MAX_TEXT_BYTES)
            .map(text -> Notes.toItem("remote", rawUrl, fileNameFromPath(path), text))
            .onErrorResume(e -> {
                ImporterItem err = new ImporterItem();
                err.setSource("remote");
                err.setOrigin(rawUrl);
                err.setError("下载失败：" + e.getMessage());
                return Mono.just(err);
            });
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
