package com.loom.admin.service;

import com.loom.admin.dto.AdminDtos;
import com.loom.admin.model.AdminAuditLog;
import com.loom.admin.repository.AuditLogMapper;
import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.settings.AppSetting;
import com.loom.common.settings.Setting;
import com.loom.common.settings.SettingsService;
import com.loom.common.util.IdGen;
import com.loom.user.model.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 后台的「可调业务参数」管理。
 *
 * <p>读走 {@link SettingsService}（带进程内缓存），写也走它（校验 + 落库 + 让缓存失效），
 * 本类只多做两件事：<b>拼后台视图</b>、<b>落审计</b>。
 *
 * <p>为什么要审计：这些值是全平台生效的（免费额度、站点上限、运行超时……），
 * 改错一次影响所有人。只留"最后是谁改的、从多少改到多少"，事后才能定位。
 *
 * <h3>错误语义</h3>
 * <ul>
 *   <li>未知键 → 404（{@link ErrorCode#NOT_FOUND}）：键名必须已经登记在 {@link AppSetting} 里，
 *       这张表不是通用键值存储；</li>
 *   <li>值不符合类型 → 400（{@link ErrorCode#PARAM_INVALID}），例如给 INT 传 "abc"、
 *       给 BOOLEAN 传 "maybe"。校验发生在落库之前，所以不会留下半截状态。</li>
 * </ul>
 */
@Service
public class AdminSettingsService {

    private static final Logger log = LoggerFactory.getLogger(AdminSettingsService.class);

    /** 审计里的目标类型（{@code audit_logs.target_type}，VARCHAR(16)） */
    private static final String TARGET_SETTING = "SETTING";

    private final SettingsService settings;
    private final AuditLogMapper audit;

    public AdminSettingsService(SettingsService settings, AuditLogMapper audit) {
        this.settings = settings;
        this.audit = audit;
    }

    /** 全部设置项（含说明、默认值、最近更新时间），按 {@link AppSetting} 声明顺序 */
    public List<AdminDtos.SettingView> list() {
        return settings.all().stream().map(AdminDtos.SettingView::of).toList();
    }

    /**
     * 改一项设置，落审计后返回该项的最新视图。
     *
     * @throws BizException 未知键（404）或值不合法（400）
     */
    @Transactional
    public AdminDtos.SettingView update(User actor, String key, String value) {
        AppSetting def = settings.describe(key).orElseThrow(() ->
                new BizException(ErrorCode.NOT_FOUND, "未知的设置项: " + key));
        String before = settings.value(def);

        Setting saved = settings.update(def.key(), value);

        record(actor, def, before, saved.getValue());
        log.info("[admin] {} 把设置项 {} 从 {} 改为 {}",
                actor.getNickname(), def.key(), before, saved.getValue());
        return AdminDtos.SettingView.of(saved);
    }

    /** 审计只记"改了哪一项、从什么改成什么" —— 这足够复盘，也不需要存整张表的历史 */
    private void record(User actor, AppSetting def, String before, String after) {
        AdminAuditLog entry = new AdminAuditLog();
        entry.setId(IdGen.of("audit"));
        entry.setActorId(actor.getId());
        entry.setActorName(actor.getNickname());
        entry.setAction(AdminAuditLog.ACTION_UPDATE_SETTING);
        entry.setTargetType(TARGET_SETTING);
        entry.setTargetId(def.key());
        entry.setTargetLabel(def.key());
        entry.setReason("值从 " + before + " 改为 " + after);
        audit.insert(entry);
    }
}
