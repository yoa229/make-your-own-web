package com.loom.web;

import com.loom.agent.service.Protocols;
import com.loom.config.DemoAccountProperties;
import com.loom.site.model.SiteStatus;

import java.util.Arrays;
import java.util.List;

/**
 * 静态元数据的响应载体。
 *
 * <p>这里的字段全是"取值全集"这类常量，<b>不含任何一条用户数据</b>。
 * 它们单独成一个接口（{@code GET /api/meta}），因为生命周期与用户数据完全不同：
 * 体积极小、一个会话内不会变、任何页面都可能用到。以前这些字段和引擎 / 模型 / 演示账号
 * 混在 {@code /api/catalog} 里一起下发，结果「我的站点」为了两条状态文案要么整包拉一遍目录，
 * 要么拿不到文案、把 {@code PUBLISHED} 直接印在页面上。
 */
public final class MetaDtos {

    private MetaDtos() {
    }

    /**
     * 一份元数据。
     *
     * <p>同一个形状服务两种场景，只有 {@code categories} 的口径不同：
     * <ul>
     *   <li>登录（{@code GET /api/meta}）：公共分类 + 当前用户自己的私有分类；</li>
     *   <li>未登录（{@code GET /api/public/meta}）：只有公共分类。</li>
     * </ul>
     * 所以这里<b>不取数</b>：分类由调用方按自己的权限算好再传进来。
     *
     * @param protocols       协议 id 列表（顺序即展示顺序），例如 ["OPENAI","ANTHROPIC"]
     * @param protocolDetails 协议 id + 展示名，前端不再自己维护映射表
     * @param statuses        站点状态机的 id + 中文 label + 配色 tone
     * @param categories      气质分类展示名（口径见上）
     */
    public record MetaView(
            List<String> protocols,
            List<Protocols.ProtocolView> protocolDetails,
            List<StatusView> statuses,
            List<String> categories
    ) {

        /**
         * @param categories 由调用方按权限筛过的分类展示名（见上）
         */
        public static MetaView of(List<String> categories) {
            return new MetaView(
                    Protocols.IDS,
                    Protocols.views(),
                    StatusView.all(),
                    categories == null ? List.of() : categories);
        }
    }

    /**
     * 站点状态的文案与配色语义。
     *
     * @param tone 前端既有色板里的语义色：draft / ready / running / blocked，
     *             直接拼给 `.status-pill` 的 `status-<tone>` 类名
     */
    public record StatusView(String id, String label, String tone) {

        /** 状态机的全集，顺序即 {@link SiteStatus} 的声明顺序 */
        public static List<StatusView> all() {
            return Arrays.stream(SiteStatus.values())
                    .map(s -> new StatusView(s.name(), s.label(), s.tone()))
                    .toList();
        }
    }

    /**
     * 演示账号。
     *
     * <p>只在 {@code loom.demo-seed=true} 时存在；关掉种子时公开演示接口返回 {@code null}，
     * 登录页就<b>不显示</b>这个入口 —— 不编一组假凭据出来。
     */
    public record DemoAccountView(String email, String password, String displayName) {

        public static DemoAccountView of(DemoAccountProperties demo) {
            return new DemoAccountView(demo.demoEmail(), demo.demoPassword(), demo.demoDisplayName());
        }
    }
}
