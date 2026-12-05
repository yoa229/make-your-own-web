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
 *   <li>模型没有 Key → 直接拒绝，提示去设置页填。</li>
 * </ul>
 *
 * <p>这里<b>不再</b>按供应商去别处找 Key：平台模型由管理员在后台填 Key，
 * 用户模型由用户自己填，两者走的是同一段代码、同一张表、同一个字段。
 * 平台模型如果管理员没填 Key，报的也是同一个错 —— 不做任何假的兜底。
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
            throw new BizException(ErrorCode.KEY_NOT_CONFIGURED,
                    "模型「" + model.getName() + "」还没有配置 API Key，请在设置页填写");
        }
        return cipher.decrypt(model.getApiKeyCipher());
    }
}
