package com.akvicor.aitags.security;

import java.util.ArrayList;
import java.util.List;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;
import org.springframework.util.StringUtils;

/**
 * 导入文章 HTML 的白名单清洗。
 *
 * <p>Markdown 笔记中可能夹带原始 HTML（脚本、事件属性、内联事件、iframe、javascript: 链接等），
 * 落库前统一经过 jsoup 白名单清洗：仅保留常见排版标签与安全属性，剥离脚本、事件处理器、
 * 内联样式与危险协议。清洗在服务端执行，不依赖前端是否关闭内嵌 HTML。</p>
 */
public final class HtmlSanitizer {

    private static final Safelist SAFELIST = buildSafelist();

    private HtmlSanitizer() {
    }

    /** 清洗片段 HTML；空入参返回空串。 */
    public static String sanitize(String html) {
        if (!StringUtils.hasText(html)) {
            return "";
        }
        Document dirty = Jsoup.parseBodyFragment(html);
        Document clean = new Cleaner(SAFELIST).clean(dirty);
        return clean.body().html();
    }

    private static Safelist buildSafelist() {
        Safelist sl = new Safelist();
        sl.addTags(
            "a", "b", "strong", "i", "em", "u", "s", "del", "ins", "sub", "sup",
            "p", "br", "blockquote", "q", "code", "pre", "kbd", "mark", "small",
            "ul", "ol", "li", "dl", "dt", "dd",
            "h1", "h2", "h3", "h4", "h5", "h6",
            "table", "thead", "tbody", "tfoot", "tr", "th", "td", "caption", "colgroup", "col",
            "img", "figure", "figcaption", "hr", "span", "div", "abbr", "var", "samp"
        );

        // 全局允许属性
        sl.addAttributes(":all", "title", "class");

        // 链接
        sl.addAttributes("a", "href", "target", "rel");
        sl.addProtocols("a", "href", "http", "https", "mailto", "tel");
        sl.addEnforcedAttribute("a", "rel", "noopener noreferrer");

        // 图片
        sl.addAttributes("img", "src", "alt", "title", "width", "height");
        sl.addProtocols("img", "src", "http", "https", "data");

        // 表格
        sl.addAttributes("th", "colspan", "rowspan", "headers");
        sl.addAttributes("td", "colspan", "rowspan", "headers");

        // 禁止引入脚本、样式、内嵌框架、表单、SVG、对象嵌入等（白名单未列出即剥离）。
        return sl;
    }

    /**
     * XSS 回归用例。每条用例包含：输入 HTML、清洗后不得出现的片段、清洗后应保留的片段。
     * 可在本地以 main 方法直接运行校验。
     */
    public static List<Case> regressionCases() {
        List<Case> cases = new ArrayList<>();
        cases.add(new Case(
            "<script>alert(1)</script><p>正文段落</p>",
            List.of("<script", "alert(1)", "</script>"),
            List.of("<p>正文段落</p>")));
        cases.add(new Case(
            "<img src=\"https://example.com/a.png\" onerror=\"alert(1)\">",
            List.of("onerror", "alert(1)"),
            safeList("img", "src=\"https://example.com/a.png\"")));
        cases.add(new Case(
            "<a href=\"javascript:alert(1)\">危险链接</a>",
            List.of("javascript:", "alert(1)"),
            List.of("危险链接")));
        cases.add(new Case(
            "<p onmouseover=\"steal()\" onclick=\"x()\">交互文本</p>",
            List.of("onmouseover", "onclick", "steal()"),
            List.of("交互文本")));
        cases.add(new Case(
            "<iframe src=\"http://evil.example\"></iframe><p>普通内容</p>",
            List.of("iframe", "evil.example"),
            List.of("<p>普通内容</p>")));
        cases.add(new Case(
            "<strong>加粗</strong> <a href=\"https://example.com\">合法链接</a>",
            List.of(),
            List.of("<strong>加粗</strong>", "https://example.com", "合法链接")));
        return cases;
    }

    private static List<String> safeList(String... fragments) {
        return List.of(fragments);
    }

    /** 运行全部回归用例，返回失败条数；0 表示全部通过。 */
    public static int runRegression() {
        int failures = 0;
        for (Case c : regressionCases()) {
            String out = sanitize(c.input());
            for (String banned : c.mustNotContain()) {
                if (out.toLowerCase().contains(banned.toLowerCase())) {
                    failures++;
                    System.err.println("[FAIL] 应剔除片段未剔除：" + banned + " => " + out);
                }
            }
            for (String kept : c.mustContain()) {
                if (!out.contains(kept)) {
                    failures++;
                    System.err.println("[FAIL] 应保留片段缺失：" + kept + " => " + out);
                }
            }
        }
        if (failures == 0) {
            System.out.println("HTML 清洗回归用例全部通过：" + regressionCases().size() + " 条。");
        }
        return failures;
    }

    /** 回归用例条目。 */
    public record Case(String input, List<String> mustNotContain, List<String> mustContain) {
    }

    /** 本地运行入口。 */
    public static void main(String[] args) {
        int failures = runRegression();
        System.exit(failures == 0 ? 0 : 1);
    }
}
