package com.loom.agent.service;

import com.loom.agent.model.ModelDef;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.user.crypto.KeyCipher;
import org.springframework.stereotype.Service;

/**
 * 解开一次模型调用要用的 API Key。
 *
 * <p>规则只剩一条：<b>Key 就写在模型自己的那一行里</b>
 * （{@code models.api_key_cipher}，AES-256-GCM）。
 * <ul>
 *   <li>模型有 Key → 解密后使用；</li>
 *   <li>模型没有 Key → 直接拒绝，并给出<b>能照着做的下一步</b>。</li>
 * </ul>
 *
 * <p>这里<b>不再</b>按供应商去别处找 Key：平台模型由管理员在后台填 Key，
 * 用户模型由用户自己填，两者走的是同一段代码、同一张表、同一个字段。
 * 平台模型如果管理员没填 Key，报的也是同一个错 —— 不做任何假的兜底。
 *
 * <h3>为什么错误文案分两档</h3>
 * 同一个 {@link ErrorCode#KEY_NOT_CONFIGURED}，"这模型没配 Key"这件事的
 * <b>负责人完全不同</b>：
 * <ul>
 *   <li>{@code category='system'}（平台模型）→ 用户<b>没有权限也没有义务</b>去填，
 *       让他"去设置页填写"是把人支到一条走不通的路上。正确指引是：
 *       管理员在管理台填，或用 {@code LOOM_PLATFORM_API_KEY} 注入；</li>
 *   <li>{@code category='user'}（自建模型）→ 是他自己的模型，去设置页就能修好。</li>
 * </ul>
 * 平台 Key 还有一个"部署时注入"的入口（{@code PlatformApiKeyInjection}），
 * 所以文案里把它写出来 —— 否则运维会以为只能一行行点后台。
 *
 * <p>返回的明文只在真正发起请求前存在，不落库、不打日志。
 */
@Service
public class KeyRouter {

    private final KeyCipher cipher;

    public KeyRouter(KeyCipher cipher) {
        this.cipher = cipher;
    }

    /** 这个模型配了 Key 吗（展示用，不解密） */
    public boolean canResolve(ModelDef model) {
        return model != null && model.hasApiKey();
    }

    /**
     * @throws BizException {@link ErrorCode#KEY_NOT_CONFIGURED} 当模型没有配 Key
     */
    public String resolve(ModelDef model) {
        if (model == null) {
            throw new BizException(ErrorCode.MODEL_UNKNOWN);
        }
        if (!model.hasApiKey()) {
            throw new BizException(ErrorCode.KEY_NOT_CONFIGURED, missingKeyMessage(model));
        }
        return cipher.decrypt(model.getApiKeyCipher());
    }

    /**
     * 没配 Key 时的可执行文案。<b>全平台只有这一份</b>。
     *
     * <p>平台模型 → 指向管理员 / 部署环境变量（用户改不了）；
     * 自建模型 → 指向设置页（用户自己能改）。
     *
     * <p>公开静态：选适配器的 {@code AgentAdapterRegistry.resolve} 会<b>在跑之前</b>
     * 就用同一个错误码把这次调用拦下来（连适配器都不进），它必须引用这里，
     * 否则两条路径的文案会各说各的 —— 用户看到的取决于哪一道闸先拦，
     * 而"平台模型没 Key，请去设置页填写"正是那种把人支到走不通的路上的文案。
     */
    public static String missingKeyMessage(ModelDef model) {
        if (model.isPlatform()) {
            return "平台模型「" + model.getName() + "」还没有配置 Key："
                    + "管理员可以在管理台填写，或用 LOOM_PLATFORM_API_KEY 环境变量注入";
        }
        return "模型「" + model.getName() + "」还没有配置 Key：请到设置页填写";
    }
}
