package com.loom.service;

import com.loom.domain.Site;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

@Service
public class SiteGenerator {
    public record Content(
            String name, String tagline, String description, String category,
            String accent, String surface, String template, String owner
    ) {}

    private record Card(String index, String title, String body) {}
    private record Theme(
            String template, String eyebrow, String label,
            List<Card> cards, String splitTitle, String splitBody,
            String ctaTitle, String ctaNote, String symbol, String artType
    ) {}

    private final String htmlTemplate;
    private final String cssTemplate;

    public SiteGenerator() {
        this.htmlTemplate = read("site/template.html");
        this.cssTemplate = read("site/template.css");
    }

    public void generate(String siteId, Content content, WorkspaceService workspace) {
        String template = safeTemplate(content.template());
        String accent = safeColor(content.accent(), "#1E4D3A");
        String surface = safeColor(content.surface(), "#F2EFE6");
        boolean dark = template.equals("radio") || template.equals("cosmos");
        String fg = dark ? "#F2EFE6" : "#171815";
        String muted = dark ? "rgba(242,239,230,.62)" : "rgba(23,24,21,.62)";
        String line = dark ? "rgba(242,239,230,.18)" : "rgba(23,24,21,.16)";
        String card = dark ? "rgba(242,239,230,.055)" : "rgba(255,255,255,.42)";
        String theme = switch (template) {
            case "radio", "cosmos" -> "theme-noir";
            case "studio" -> "theme-studio";
            case "bookstore" -> "theme-paper";
            default -> "theme-soft";
        };
        Theme t = theme(template, content.name());
        String cards = t.cards().stream().map(c -> """
                <article class="card">
                  <span class="card-index">%s</span>
                  <h3>%s</h3>
                  <p>%s</p>
                  <span class="card-arrow">↗</span>
                </article>
                """.formatted(escape(c.index()), escape(c.title()), escape(c.body()))
        ).reduce("", String::concat);

        String html = htmlTemplate
                .replace("{{NAME}}", escape(content.name()))
                .replace("{{TAGLINE}}", escape(content.tagline()))
                .replace("{{DESCRIPTION}}", escape(content.description()))
                .replace("{{OWNER}}", escape(content.owner()))
                .replace("{{THEME}}", theme)
                .replace("{{TEMPLATE}}", template)
                .replace("{{LABEL}}", escape(t.label()))
                .replace("{{EYEBROW}}", escape(t.eyebrow()))
                .replace("{{CARDS}}", cards)
                .replace("{{SPLIT_TITLE}}", escape(t.splitTitle()))
                .replace("{{SPLIT_BODY}}", escape(t.splitBody()))
                .replace("{{CTA_TITLE}}", escape(t.ctaTitle()))
                .replace("{{CTA_NOTE}}", escape(t.ctaNote()))
                .replace("{{SYMBOL}}", escape(t.symbol()))
                .replace("{{ART_TYPE}}", escape(t.artType()));

        String css = cssTemplate
                .replace("__BG__", surface)
                .replace("__FG__", fg)
                .replace("__MUTED__", muted)
                .replace("__LINE__", line)
                .replace("__ACCENT__", accent)
                .replace("__CARD__", card);

        workspace.write(siteId, "index.html", html);
        workspace.write(siteId, "styles.css", css);
        workspace.write(siteId, "app.js", "document.documentElement.classList.add('ready');\n");
    }

    public Content contentFor(Site site, String idea) {
        String template = templateFor(site.getCategory(), site.getName());
        String tagline = site.getTagline() == null || site.getTagline().isBlank()
                ? defaultTagline(template) : site.getTagline();
        String description = idea == null || idea.isBlank() ? defaultDescription(template) : idea;
        String accent = switch (template) {
            case "radio" -> "#D9FF45";
            case "cosmos" -> "#C4B5FD";
            case "studio" -> "#1F2A24";
            case "cafe" -> "#B85C38";
            case "bookstore" -> "#D84A3A";
            case "florist" -> "#3F5B45";
            default -> "#1E4D3A";
        };
        String surface = switch (template) {
            case "radio" -> "#10110F";
            case "cosmos" -> "#090A12";
            case "studio" -> "#E6E2D8";
            case "cafe" -> "#EFE6D6";
            case "bookstore" -> "#F4EFE2";
            case "florist" -> "#F1EDE3";
            default -> "#F2EFE6";
        };
        return new Content(site.getName(), tagline, description, site.getCategory(),
                accent, surface, template, site.getOwner().getName());
    }

    public String templateFor(String category, String name) {
        String c = (category + " " + name).toLowerCase(Locale.ROOT);
        if (c.contains("花") || c.contains("植物") || c.contains("生活")) return "florist";
        if (c.contains("咖啡") || c.contains("食物") || c.contains("甜点")) return "cafe";
        if (c.contains("音乐") || c.contains("播客") || c.contains("电台")) return "radio";
        if (c.contains("建筑") || c.contains("设计") || c.contains("工作室")) return "studio";
        if (c.contains("星") || c.contains("天文") || c.contains("数字艺术")) return "cosmos";
        if (c.contains("书") || c.contains("阅读") || c.contains("出版")) return "bookstore";
        return "editorial";
    }

    private Theme theme(String template, String name) {
        return switch (template) {
            case "florist" -> new Theme("florist", "FLOWER STUDIO / 01", "花房", List.of(
                    new Card("01", "当季花束", "按节气与花期搭配，不追随时令之外的花。"),
                    new Card("02", "日常养护", "换水、修枝、光照。让一束花多停留几天。"),
                    new Card("03", "花艺委托", "婚礼、展览、空间。先聊聊你想表达什么。")
            ), "花不是装饰。", "它是时间、气候与手的痕迹。我们更喜欢那些不完美的枝条，它们让一个空间有了呼吸。",
                    "预约到店", "周二至周日 10:00–19:00 · 需提前一天", "❋", "STEM / BLOOM / LIGHT");
            case "cafe" -> new Theme("cafe", "COFFEE & QUIET / 02", "咖啡", List.of(
                    new Card("01", "本周豆单", "浅烘花果调，手冲与奶咖各一支。"),
                    new Card("02", "甜点", "每天只做两盘，卖完就收。"),
                    new Card("03", "到店", "靠窗的位置留给一个人来的人。")
            ), "把时间煮慢一点。", "我们不催你走。咖啡凉了可以再热，书翻到一半可以下次继续。这里适合把下午过完。",
                    "看看本周豆单", "周三至周一 09:00–18:00 · 周二休息", "◒", "SLOW / WARM / DAILY");
            case "radio" -> new Theme("radio", "INDEPENDENT RADIO / 03", "电台", List.of(
                    new Card("ON AIR", "正在播出", "午夜之后，播放城市里没有被听见的声音。"),
                    new Card("12 期", "节目", "访谈、现场、田野录音。每周更新。"),
                    new Card("JOIN", "订阅", "不追热点，只把值得重听的东西寄给你。")
            ), "耳朵是最先醒来的。", "我们把麦克风放在巷口、天台、末班车上。那些被忽略的响动，构成了一个城市的底噪。",
                    "收听最新一期", "每周五 23:00 更新 · 不设回放期限", "◉", "SIGNAL / 88.7 / NIGHT");
            case "studio" -> new Theme("studio", "SPATIAL PRACTICE / 04", "空间", List.of(
                    new Card("01", "住宅", "让日常的动线变得安静。"),
                    new Card("02", "展陈", "为作品找到它需要的距离。"),
                    new Card("03", "改造", "保留旧的，加入必要的。")
            ), "我们做的不是造型。", "是光线落下来的方式，是人走进来之后，身体先于语言做出的反应。空间应该让人松一口气。",
                    "查看项目", "上海 / 杭州 · 接受小型委托", "⌑", "LIGHT / PLAN / VOLUME");
            case "cosmos" -> new Theme("cosmos", "NIGHT SKY ROOM / 05", "星馆", List.of(
                    new Card("20:30", "今夜天象", "行星、月相与一场不赶时间的讲解。"),
                    new Card("预约", "穹顶场次", "每场 28 人，关灯之后只剩星光。"),
                    new Card("MORE", "关于", "一台老望远镜，和一群抬头的人。")
            ), "抬头这件事，需要练习。", "城市太亮，我们经常忘记头顶还有另一套时间。这里把灯关掉，让你重新看见。",
                    "预约今夜场次", "周四至周日 19:00–22:00 · 阴天顺延", "✦", "ORBIT / 21:30 / DOME");
            case "bookstore" -> new Theme("bookstore", "BOOKS & PAPER / 06", "书店", List.of(
                    new Card("01", "本周选书", "七本关于远方、手作与离开的书。"),
                    new Card("02", "旧书交换", "带一本你读完的书，换一本别人的。"),
                    new Card("03", "小展", "每两个月，把一个编辑的案头搬进店里。")
            ), "书店是城市的留白。", "不卖畅销榜，只卖有人认真写过的句子。你可以站着读很久，也可以什么都不买。",
                    "浏览本周书目", "周二至周日 11:00–20:00 · 周一整理书架", "⌁", "PAPER / FOLD / FLIGHT");
            default -> new Theme("editorial", "PERSONAL SITE / 07", "手记", List.of(
                    new Card("01", "关于", "一些正在做的事，和一些还没想清楚的事。"),
                    new Card("02", "作品", "不追求完整，先让它们被看见。"),
                    new Card("03", "联系", "写信比留言更可靠。")
            ), "先做一个小的。", "不等到准备好，也不等到完美。网站是一块可以反复修改的地方，像一张永远没写完的稿纸。",
                    "读一读", "一个由「" + name + "」维护的个人角落", "◇", "THOUGHT / FORM / PLACE");
        };
    }

    private String defaultTagline(String template) {
        return switch (template) {
            case "florist" -> "把山野的花，带回日常。";
            case "cafe" -> "一杯山雾，半日留白。";
            case "radio" -> "在噪声里，听见自己。";
            case "studio" -> "空间是光的容器。";
            case "cosmos" -> "为迷路的人，保存一整片星空。";
            case "bookstore" -> "书页之间，有一架纸飞机。";
            default -> "把想法，做成一个地方。";
        };
    }

    private String defaultDescription(String template) {
        return switch (template) {
            case "florist" -> "一间只卖当季野花的小花房。安静、克制，有一点手作感。";
            case "cafe" -> "一间把时间煮慢的咖啡店。靠窗的位置留给一个人来的人。";
            case "radio" -> "一档不追热点的独立电台。把麦克风放在巷口、天台和末班车上。";
            case "studio" -> "一个关注光、材料与日常动线的空间工作室。";
            case "cosmos" -> "一座城市里的小型星空馆。关灯之后，只剩星光。";
            case "bookstore" -> "一家不卖畅销榜的独立书店，留一块地方给慢慢读的人。";
            default -> "一个由你维护的个人角落，正在慢慢长出来。";
        };
    }

    private String safeTemplate(String template) {
        return switch (template) {
            case "florist", "cafe", "radio", "studio", "cosmos", "bookstore" -> template;
            default -> "editorial";
        };
    }

    private String safeColor(String value, String fallback) {
        return value != null && value.matches("#[0-9a-fA-F]{6}") ? value : fallback;
    }

    private String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private String read(String path) {
        try {
            return new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("缺少站点模板: " + path, e);
        }
    }
}
