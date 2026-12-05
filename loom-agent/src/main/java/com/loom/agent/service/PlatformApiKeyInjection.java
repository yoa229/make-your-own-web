package com.loom.agent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.loom.agent.model.ModelDef;
import com.loom.agent.repository.ModelMapper;
import com.loom.user.crypto.KeyCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 部署时给<b>平台模型</b>注入 API Key：{@code LOOM_PLATFORM_API_KEY}。
 *
 * <h3>为什么需要它</h3>
 * 平台免费额度是"平台出 Key、用户免费用"这件事的全部前提。但内置种子
 * （{@code CatalogService.defaultModels}）刻意<b>不写 Key</b>，于是全新部署上：
 * 两个平台模型存在、显示着、额度也写着 50 万，可 {@code api_key_cipher} 是空的 ——
 * 用户选中它们必然报 {@code 60001 KEY_NOT_CONFIGURED}；为了能用，用户只好自建一个
 * {@code category='user'} 的模型填自己的 Key，而自建模型是<b>不限额</b>的，
 * 于是"系统免费额度"从头到尾一次都没发生过。这就是这个类要补上的那一环。
 *
 * <h3>只填空的，绝不覆盖</h3>
 * 判定与写入是<b>同一条带条件的 UPDATE</b>：
 * <pre>
 *   UPDATE models SET api_key_cipher = ?
 *    WHERE id = ? AND category = 'system'
 *      AND (api_key_cipher IS NULL OR api_key_cipher = '')
 * </pre>
 * 好处有两个：
 * <ol>
 *   <li>管理员后来在后台改过 Key 的平台模型<b>一个字节都不会被动</b> —— 重启不会把他的改动冲掉；</li>
 *   <li>即使两个进程同时启动，也只有一个能写成功（条件里包含"当前还是空的"），
 *       后面的那个影响 0 行，不会被当成"注入了一个"。</li>
 * </ol>
 * 注意不能拿密文做比较来判断"是不是同一个 Key"：{@link KeyCipher} 每次加密用随机 IV，
 * 同一把明文两次加密结果不同 —— 所以幂等性只能靠上面那个 WHERE 条件，而不是值相等。
 *
 * <h3>没配环境变量时</h3>
 * 什么都不写，只打一条 WARN，把"用户将无法使用免费额度"和两条出路说清楚。
 * 平台模型一行都没有时（全新库、种子还没落）不报警 —— 那时还没有任何东西是坏的。
 *
 * <h3>为什么只有"配了 Key"这条路径才补种子</h3>
 * 平台模型是<b>第一次读目录时</b>才落库的（{@code CatalogService.seedMissing}）。
 * 全新部署 + 配了 Key 时，这里先把种子补齐，再注入 —— 否则启动这一刻库里根本没有模型，
 * 注入无从谈起（等下次重启就晚了：第一批用户已经撞上"没 Key"了）。
 * 而<b>没配 Key 时不补种子</b>：那时补进去的只是两个用不了的模型，
 * 还会让启动钩子产生写库副作用（测试库会被种子污染）。
 *
 * <h3>多供应商</h3>
 * 只有一个通用变量，不分 {@code LOOM_PLATFORM_API_KEY_DEEPSEEK} 之类：
 * 这份种子里的平台模型同属一个供应商，一把 Key 全部搞定；真要多供应商时，
 * 管理员仍然可以在管理台给每个模型单独填 Key（那是既有能力，本类不抢它的活）。
 *
 * <p>{@code @Order(LOWEST_PRECEDENCE)}：排在 {@code DemoDataInitializer}
 * （它负责建第一个管理员并补齐平台模型归属）之后，这样补出来的种子归属直接是对的。
 * {@link DependsOnDatabaseInitialization} 保证它在 {@code schema.sql} 建表之后跑。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@DependsOnDatabaseInitialization
public class PlatformApiKeyInjection implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PlatformApiKeyInjection.class);

    /** 环境变量名（Spring 宽松绑定：{@code LOOM_PLATFORM_API_KEY} → {@code loom.platform-api-key}） */
    public static final String ENV_NAME = "LOOM_PLATFORM_API_KEY";

    private final ModelMapper models;
    private final CatalogService catalog;
    private final KeyCipher cipher;
    private final String platformApiKey;

    public PlatformApiKeyInjection(
            ModelMapper models, CatalogService catalog, KeyCipher cipher,
            @Value("${loom.platform-api-key:}") String platformApiKey
    ) {
        this.models = models;
        this.catalog = catalog;
        this.cipher = cipher;
        this.platformApiKey = platformApiKey;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (isBlank(platformApiKey)) {
            warnMissingEnvKey();
            return;
        }
        // 配了 Key：先保证平台模型存在（全新库在启动这一刻还没落种子）
        catalog.seedMissing();
        int injected = inject(platformApiKey);
        if (injected > 0) {
            log.info("[agent] 已从 {} 为 {} 个平台模型注入 Key", ENV_NAME, injected);
        } else {
            log.info("[agent] 平台模型的 Key 都已在库里，{} 本次没有写入任何一行"
                    + "（只填空值，不覆盖已有 Key）", ENV_NAME);
        }
    }

    private void warnMissingEnvKey() {
        List<String> missing = systemModels().stream()
                .filter(model -> !model.hasApiKey())
                .map(ModelDef::getId)
                .toList();
        if (missing.isEmpty()) {
            // 没有平台模型（全新库），或者每一个都已经有 Key —— 没有可报的事
            return;
        }
        log.warn("""
                [agent] 平台模型没有 Key（{}），用户将无法使用免费额度。
                        二选一：① 在管理台给这些模型填写 API Key；
                                ② 设置环境变量 {} 后重启（启动时会自动注入到所有缺 Key 的平台模型）。
                """, missing, ENV_NAME);
    }

    /**
     * 把 {@code rawKey} 注入到<b>所有缺 Key 的平台模型</b>上。
     *
     * <p>包级可见：启动钩子与测试走同一条路径（测试里直接喂不同的值，不用改环境变量）。
     *
     * @param rawKey 明文 Key；空白时什么也不做
     * @return 真正写入的行数（已有 Key 的平台模型不计入）
     */
    int inject(String rawKey) {
        if (isBlank(rawKey)) {
            return 0;
        }
        String plaintext = rawKey.trim();
        int injected = 0;
        for (ModelDef model : systemModels()) {
            // 第一道闸：内存里先跳过明显有 Key 的（省一次 UPDATE，也让日志更准）
            if (model.hasApiKey()) {
                continue;
            }
            String encrypted = cipher.encrypt(plaintext);
            // 第二道闸（真正的保证）：条件里带上"当前仍为空"，写与判在同一条语句里
            int rows = models.update(null, new LambdaUpdateWrapper<ModelDef>()
                    .eq(ModelDef::getId, model.getId())
                    .eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM)
                    .and(w -> w.isNull(ModelDef::getApiKeyCipher)
                            .or().eq(ModelDef::getApiKeyCipher, ""))
                    .set(ModelDef::getApiKeyCipher, encrypted)
                    .setSql("updated_at = CURRENT_TIMESTAMP(3)"));
            if (rows > 0) {
                injected++;
                // 只报 id：绝不打印 Key（连前后几位都不打 —— 生产日志常被集中收集）
                log.info("[agent] 平台模型 {} 已从 {} 注入 Key", model.getId(), ENV_NAME);
            }
        }
        return injected;
    }

    /** 只读 {@code category='system'} 的行；<b>不</b>触发种子（那会写库） */
    private List<ModelDef> systemModels() {
        return models.selectList(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getCategory, ModelDef.CATEGORY_SYSTEM)
                .orderByAsc(ModelDef::getSortOrder)
                .orderByAsc(ModelDef::getId));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
