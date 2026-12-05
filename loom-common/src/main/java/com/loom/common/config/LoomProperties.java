package com.loom.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 部署配置：<b>只有"这台机器装在哪"与密钥</b>，没有业务参数。
 *
 * <p>业务参数（额度、超时、站点上限、输出上限……）全部搬进了数据库
 * （{@code app_settings} 表，见 {@code com.loom.common.settings.SettingsService}），
 * 管理员在后台就能改，改完立刻生效，不需要动 yml、更不需要重启。
 *
 * <p>留在这里的三项有共同点 —— 它们<b>不该给管理员改</b>：
 * <ul>
 *   <li>密钥/凭据：{@code secret-key}；</li>
 *   <li>文件系统位置：{@code data-dir}（站点工作区、发布产物、版本库都在里面）；</li>
 *   <li>宿主机装了什么：{@code git-exe}（找不到就回退到 PATH 上的 git）。</li>
 * </ul>
 * 另外 {@code loom.model.base-urls}（供应商兜底 Base URL）也还在 yml：它是"上游地址"，
 * 属于部署环境，不是可调业务参数（见 {@code ModelProperties}）。
 *
 * @param dataDir   数据根目录（站点工作区、发布产物、Git 版本库都在里面；业务记录在 MySQL）
 * @param secretKey 加密主密钥（Base64 编码的 32 字节），用于加密模型/用户的 API Key。
 *                  <b>不配置不会拒绝启动</b>：首次运行会自动生成到 {@code {data-dir}/.secret-key} 并打 WARN。
 * @param gitExe    git 可执行文件；不存在时回退到 PATH 上的 git
 */
@ConfigurationProperties(prefix = "loom")
public record LoomProperties(
        @DefaultValue("./data") String dataDir,
        String secretKey,
        @DefaultValue("git") String gitExe
) {
    public boolean hasSecretKey() {
        return secretKey != null && !secretKey.isBlank();
    }
}
