package com.akvicor.aitags.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.util.StringUtils;

import reactor.core.publisher.Mono;
import run.halo.aifoundation.AiModelService;
import run.halo.aifoundation.chat.GenerateTextRequest;
import run.halo.aifoundation.chat.GenerateTextResult;
import run.halo.aifoundation.chat.LanguageModel;
import run.halo.app.core.extension.content.Category;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

import com.akvicor.aitags.setting.TagSettings;
import com.akvicor.aitags.setting.TagSettingService;

/**
 * 文章归类服务。
 *
 * <p>判定顺序：规则按多信号加权粗筛，命中明确直接落；不中再交 AI 从站点全部分类里精判；
 * 仍判不中或模型不可用时兜底到默认分类。规则与 AI 都以分类描述（收录口径）为依据，
 * 不再靠标准大类名与分类名猜配对。
 *
 * <p>信号权重：标题 &gt; 标签 ≈ 简介 &gt; 目录大纲；长正文仅在前述信号缺失时兜底。
 */
public class CategoryAssignService {

    private static final Logger log = LoggerFactory.getLogger(CategoryAssignService.class);
    private static final int MAX_BODY_LENGTH = 500;

    /** 主题簇：aliases 用于把站点分类绑到簇，words 用于规则打分命中。 */
    private record Cluster(String key, List<String> aliases, List<String> words) {
    }

    private static final List<Cluster> CLUSTERS = List.of(
        new Cluster("tech",
            List.of("技术", "科技", "it", "开发", "编程", "代码", "计算机", "程序", "软件",
                "笔记", "教程", "知识库", "知技", "汇笺", "knowledge", "tech", "dev"),
            List.of("nmap", "sqlmap", "fscan", "gcc", "vi编辑器", "miniconda", "linux", "http",
                "springboot", "python", "命令", "gui", "scan", "curl", "mysql", "django", "js",
                "css", "html", "nginx", "部署", "代码", "编程", "脚本", "报错", "bug", "程序",
                "开发", "数据库", "服务器", "配置", "环境", "node", "java", "redis", "git",
                "docker", "shodan", "markdown", "网络", "排查", "前端", "后端", "接口", "终端",
                "命令行", "备份", "halo", "博客", "开源", "框架", "组件", "主题开发", "教程",
                "工具", "软件", "系统", "站点", "后台", "渗透", "安全", "漏洞", "端口", "扫描",
                "运维", "压缩", "权限", "目录结构", "虚拟机", "kali", "vmware", "虚拟环境",
                "虚拟主机", "信息收集", "sql", "查询", "表结构", "数据结构")),
        new Cluster("life",
            List.of("生活", "日常", "家居", "随笔", "日记", "居家", "休闲", "live", "life"),
            List.of("日记", "随笔", "生活", "日常", "感悟", "心情", "美食", "旅行", "游记",
                "照片", "随记", "杂记", "周末", "家人", "收纳", "保养", "绿植", "多肉", "养护",
                "盆栽", "衣柜", "衣物", "净水器", "滤芯", "家居", "书房", "桌面布置", "选购",
                "花草", "厨房", "卧室", "生活记录", "居家", "宠物", "菜谱")),
        new Cluster("creative",
            List.of("创作", "写作", "小说", "文学", "文案", "散文", "诗歌", "故事"),
            List.of("剧本", "大纲", "角色", "文案", "分幕", "章节", "台词", "独白", "小说",
                "故事", "视频制作", "提示词", "写作", "散文", "诗歌", "读书笔记", "阅读",
                "创作", "书评", "影评", "思路", "思考", "随想", "文学")),
        new Cluster("news",
            List.of("资讯", "行业", "新闻", "动态", "news", "industry"),
            List.of("资讯", "行业", "新闻", "动态", "报道", "周报", "月报", "热点", "趋势")),
        new Cluster("works",
            List.of("作品", "案例", "项目", "portfolio", "works", "selected"),
            List.of("作品", "案例", "项目", "成品", "demo", "实战", "作品集")),
        new Cluster("announce",
            List.of("公告", "通知", "站点", "announcement", "notice"),
            List.of("公告", "通知", "启事", "声明", "更新日志", "版本更新", "更新记录",
                "版本日志", "changelog")));

    /** 绑定到主题簇的分类。cluster 为空表示该分类不参与规则打分，仅作为 AI 候选。 */
    private record Bound(String name, String displayName, String description, String cluster) {
    }

    private final ReactiveExtensionClient client;
    private final ExtensionGetter extensionGetter;
    private final TagSettingService settingService;

    public CategoryAssignService(ReactiveExtensionClient client,
                                 ExtensionGetter extensionGetter,
                                 TagSettingService settingService) {
        this.client = client;
        this.extensionGetter = extensionGetter;
        this.settingService = settingService;
    }

    /** 供前端下拉展示的现有分类。 */
    public Mono<List<Map<String, Object>>> listCategories() {
        return loadIndex().map(idx -> idx.cats.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", c.getMetadata().getName());
            m.put("displayName", displayName(c));
            m.put("slug", slug(c));
            return m;
        }).toList());
    }

    /**
     * 判定文章应归入的分类 metadataName。
     *
     * @param ctx   文章信号（标题/标签/简介/目录/兜底正文）
     * @param useAi 规则不中时是否允许调用 AI 兜底
     */
    public Mono<String> assign(AssignContext ctx, boolean useAi) {
        return loadIndex().flatMap(idx -> {
            String ruleHit = matchByRule(idx, ctx);
            if (ruleHit != null) {
                return Mono.just(ruleHit);
            }
            if (!useAi) {
                return Mono.just(idx.defaultName);
            }
            return aiPick(idx, ctx)
                .map(name -> name != null ? name : idx.defaultName)
                .onErrorResume(e -> {
                    log.warn("AI 归类失败，兜底默认分类：{}", e.getMessage());
                    return Mono.just(idx.defaultName);
                });
        });
    }

    private Mono<CatIndex> loadIndex() {
        return client.listAll(Category.class, ListOptions.builder().build(), Sort.unsorted())
            .collectList()
            .map(CatIndex::new);
    }

    private String matchByRule(CatIndex idx, AssignContext ctx) {
        // 标题 / 标签权重更高，先单独判定，避免正文泛词抢占。
        String head = normalize(ctx.title() + " " + String.join(" ", ctx.tags()));
        String headHit = scoreMatch(idx, head, 2);
        if (headHit != null) {
            return headHit;
        }
        String rest = normalize(ctx.excerpt() + " " + ctx.headings() + " " + truncate(ctx.body()));
        return scoreMatch(idx, rest, 1);
    }

    /** 按各分类绑定簇的命中词数计分，返回得分最高且大于 0 的分类。 */
    private String scoreMatch(CatIndex idx, String text, int weight) {
        String bestName = null;
        int bestScore = 0;
        for (Bound b : idx.bounds) {
            if (b.cluster() == null) {
                continue;
            }
            Cluster cluster = findCluster(b.cluster());
            if (cluster == null) {
                continue;
            }
            int score = 0;
            for (String word : cluster.words()) {
                String w = normalize(word);
                if (!w.isEmpty() && text.contains(w)) {
                    score += weight;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestName = b.name();
            }
        }
        return bestScore > 0 ? bestName : null;
    }

    private Cluster findCluster(String key) {
        for (Cluster c : CLUSTERS) {
            if (c.key().equals(key)) {
                return c;
            }
        }
        return null;
    }

    private Mono<String> aiPick(CatIndex idx, AssignContext ctx) {
        if (idx.cats.isEmpty()) {
            return Mono.empty();
        }
        return settingService.getSettings()
            .flatMap(settings -> extensionGetter.getEnabledExtension(AiModelService.class)
                .flatMap(service -> resolveModel(service, settings)
                    .flatMap(model -> ModelRetry.withRetry(model.generateText(buildAiRequest(idx, ctx, settings))))))
            .map(this::resultText)
            .map(text -> matchDisplayName(idx, text));
    }

    private Mono<LanguageModel> resolveModel(AiModelService service, TagSettings settings) {
        return StringUtils.hasText(settings.getModelName())
            ? service.languageModel(settings.getModelName())
            : service.languageModel();
    }

    private String matchDisplayName(CatIndex idx, String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        String norm = normalize(text);
        // 1. 先按分类原名包含匹配。
        for (Category c : idx.cats) {
            String dn = displayName(c);
            if (StringUtils.hasText(dn) && norm.contains(normalize(dn))) {
                return c.getMetadata().getName();
            }
        }
        // 2. 簇别名归一：模型输出近义表述时，映射回绑定该簇的分类。
        for (Cluster cluster : CLUSTERS) {
            boolean hit = cluster.aliases().stream()
                .anyMatch(alias -> norm.contains(normalize(alias)));
            if (hit) {
                for (Bound b : idx.bounds) {
                    if (cluster.key().equals(b.cluster())) {
                        return b.name();
                    }
                }
            }
        }
        return null;
    }

    private GenerateTextRequest buildAiRequest(CatIndex idx, AssignContext ctx, TagSettings settings) {
        StringBuilder prompt = new StringBuilder();
        if (StringUtils.hasText(ctx.title())) {
            prompt.append("文章标题：").append(ctx.title().trim()).append("\n");
        }
        if (!ctx.tags().isEmpty()) {
            prompt.append("文章标签：").append(String.join("、", ctx.tags())).append("\n");
        }
        if (StringUtils.hasText(ctx.excerpt())) {
            prompt.append("文章简介：").append(ctx.excerpt().trim()).append("\n");
        }
        if (StringUtils.hasText(ctx.headings())) {
            prompt.append("目录大纲：").append(ctx.headings().trim()).append("\n");
        }
        prompt.append("\n可选分类（只能从中选一个，原样输出分类名）：").append(optionList(idx));
        String system = "你是博客分类助手。根据文章标题、标签、简介和目录大纲，从给定分类中选出最贴合的一个。"
            + "必须原样输出可选分类中的某一个分类名，不要编号、解释、标点、括号或 JSON；"
            + "若多个接近，选主题最集中的一个。";
        return GenerateTextRequest.builder()
            .system(system)
            .prompt(prompt.toString())
            .maxOutputTokens(64)
            .temperature(settings.getTemperature())
            .build();
    }

    private String optionList(CatIndex idx) {
        StringBuilder opts = new StringBuilder();
        for (Category c : idx.cats) {
            String dn = displayName(c);
            String desc = description(c);
            if (opts.length() > 0) {
                opts.append("、");
            }
            opts.append(dn);
            if (StringUtils.hasText(desc)) {
                opts.append("（收录：").append(desc).append("）");
            }
        }
        return opts.toString();
    }

    private String resultText(GenerateTextResult result) {
        if (result == null) {
            return "";
        }
        String text = result.getText();
        if (!StringUtils.hasText(text)) {
            text = result.getOutputText();
        }
        return text == null ? "" : text;
    }

    private String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() > MAX_BODY_LENGTH ? body.substring(0, MAX_BODY_LENGTH) : body;
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase(Locale.ROOT)
            .replaceAll("[\\s_\\-—–（）()【】\\[\\]：:，,。.、·/]+", "");
    }

    private static String displayName(Category c) {
        return c.getSpec() == null ? "" : c.getSpec().getDisplayName();
    }

    private static String slug(Category c) {
        return c.getSpec() == null ? "" : c.getSpec().getSlug();
    }

    private static String description(Category c) {
        return c.getSpec() == null ? "" : c.getSpec().getDescription();
    }

    /** 站点分类内存索引：全量候选、簇绑定、默认分类。 */
    private class CatIndex {
        private final List<Category> cats;
        private final List<Bound> bounds;
        private final String defaultName;

        private CatIndex(List<Category> cats) {
            this.cats = cats == null ? List.of() : cats;
            List<Bound> boundList = new ArrayList<>();
            String def = null;
            for (Category c : this.cats) {
                String cluster = matchCluster(c);
                boundList.add(new Bound(c.getMetadata().getName(), displayName(c), description(c), cluster));
                String dn = normalize(displayName(c));
                String slug = normalize(slug(c));
                String desc = normalize(description(c));
                if (desc.contains("默认") || "default".equals(slug)) {
                    def = c.getMetadata().getName();
                }
            }
            this.bounds = boundList;
            this.defaultName = def;
        }

        private String matchCluster(Category c) {
            String dn = normalize(displayName(c));
            String slug = normalize(slug(c));
            // 只按分类名与 slug 绑定主题簇；分类描述是 AI 生成的自由文本，含泛词会误绑，不参与配对。
            for (Cluster cluster : CLUSTERS) {
                boolean hit = cluster.aliases().stream().anyMatch(a -> {
                    String n = normalize(a);
                    return !n.isEmpty() && (dn.contains(n) || slug.contains(n));
                });
                if (hit) {
                    return cluster.key();
                }
            }
            return null;
        }
    }
}
