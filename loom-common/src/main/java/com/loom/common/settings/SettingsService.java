package com.loom.common.settings;

import com.loom.common.api.BizException;
import com.loom.common.api.ErrorCode;
import com.loom.common.util.Timestamps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 可调业务参数的读写口。所有模块都从这里拿值，<b>不再从 {@code application.yml} 读</b>。
 *
 * <h3>种子：只补缺，不覆盖</h3>
 * 默认值来自 {@link AppSetting}。{@link #seedMissing()} 只在库里不存在的键上插一行，
 * 已存在的一律不动 —— 与引擎/模型目录（{@code CatalogService}）是同一套语义：
 * 库是权威数据源，代码里的常量只是"第一次启动的初始值"。
 * 生产环境由 {@code loom-boot} 的启动钩子调一次；读接口在缓存装载时也会顺手补一次，
 * 所以"表被清空了"这类状态能被下一次读取自愈（和目录一样）。
 *
 * <h3>缓存</h3>
 * 一次全表读进 {@link ConcurrentHashMap}，之后每次 {@code intValue(...)} 都是内存操作。
 * 这张表是个位数行、值都是小字符串，缓存几乎没有成本，却让"每次发模型请求都查一次库"
 * 变成不可能发生的事。{@link #update} 与 {@link #seedMissing} 之后<b>立即失效</b>，
 * 所以管理员改完下一个请求就能看到新值（不需要重启）。
 *
 * <p>缓存是<b>进程内</b>的：多实例部署时，一个实例改了值，另一个实例要等它自己失效
 * （重启或改一次值）才看得到。本平台是单实例单体应用，够用；真要多实例再换外部分发。
 *
 * <h3>读失败怎么办</h3>
 * 库里被手工写坏（例如 {@code max-site-files="五十"}）时不抛异常，退回
 * {@link AppSetting#defaultValue()} 并打 WARN —— 一次误改不该让整个服务不可用。
 * <b>写</b>入口（{@link #update}）相反：严格校验，非法值当场拒绝。
 */
@Service
public class SettingsService {

    private static final Logger log = LoggerFactory.getLogger(SettingsService.class);

    private final SettingMapper settings;

    /** 键 → 值。缓存的是"库里存了什么"，缺键时的默认值在 {@link #value} 里回落 */
    private final Map<String, String> cached = new ConcurrentHashMap<>();

    /** 缓存是否已经装载过（volatile：无锁读路径只看这一个标志） */
    private volatile boolean loaded;

    public SettingsService(SettingMapper settings) {
        this.settings = settings;
    }

    // ------------------------------------------------------------ 读

    /**
     * 原始字符串值；库里没有这一项（或值为 NULL）时返回 {@link AppSetting#defaultValue()}。
     */
    public String value(AppSetting def) {
        String stored = view().get(def.key());
        return stored == null ? def.defaultValue() : stored;
    }

    /** 整数设置项 */
    public int intValue(AppSetting def) {
        String raw = value(def);
        Integer parsed = def.type().tryParseInt(raw);
        if (parsed == null) {
            return fallbackInt(def, raw);
        }
        return parsed;
    }

    /** 长整数设置项（免费额度那种量级） */
    public long longValue(AppSetting def) {
        String raw = value(def);
        Long parsed = def.type().tryParseLong(raw);
        if (parsed == null) {
            return fallbackLong(def, raw);
        }
        return parsed;
    }

    /** 布尔设置项 */
    public boolean booleanValue(AppSetting def) {
        Boolean parsed = def.type().tryParseBoolean(value(def));
        if (parsed == null) {
            log.warn("[settings] {} 的值「{}」不是 true/false，按默认值 {} 处理",
                    def.key(), value(def), def.defaultValue());
            return "true".equalsIgnoreCase(def.defaultValue());
        }
        return parsed;
    }

    /**
     * 词表型设置项（例如 {@code model.reasoning-effort}）：返回的<b>一定是合法取值之一</b>。
     *
     * <p>写入口（{@link #update}）是严格的，但读路径必须宽松：有人手工改库、或者
     * 老版本留下的值不在词表里时，退回默认值并打 WARN ——
     * 一个误改不该让每一次模型调用都失败，更不该让整个服务起不来。
     */
    public String choiceValue(AppSetting def) {
        String raw = value(def);
        if (def.accepts(raw)) {
            return raw.trim().toLowerCase(Locale.ROOT);
        }
        log.warn("[settings] {} 的值「{}」不在可选值 {} 里，按默认值 {} 处理",
                def.key(), raw, def.choices(), def.defaultValue());
        return def.defaultValue();
    }

    /**
     * 全部设置项（含 {@code description / valueType / updatedAt}），按 {@link AppSetting}
     * 的声明顺序排；表里多出来的未知键排在最后（按键名）。后台列表用。
     */
    public List<Setting> all() {
        seedMissing();
        List<Setting> rows = new ArrayList<>(settings.selectList(null));
        rows.sort(Comparator
                .comparingInt((Setting row) -> AppSetting.find(row.getKey())
                        .map(Enum::ordinal).orElse(Integer.MAX_VALUE))
                .thenComparing(row -> row.getKey() == null ? "" : row.getKey()));
        return rows;
    }

    // ------------------------------------------------------------ 写

    /**
     * 补种：只插入库里不存在的键，已存在的值一个字节都不动。
     *
     * @return 实际插入的行数（没有缺项时是 0，且不产生任何写入）
     */
    public synchronized int seedMissing() {
        Set<String> existing = new HashSet<>();
        for (Setting row : settings.selectList(null)) {
            if (row.getKey() != null) {
                existing.add(row.getKey());
            }
        }
        int inserted = insertMissing(existing);
        if (inserted > 0) {
            invalidate();
            log.info("[settings] 补入 {} 项默认设置", inserted);
        }
        return inserted;
    }

    /**
     * 改一项设置。
     *
     * <p>值按 {@link AppSetting#type()} 严格校验并归一化后才落库；键必须已经登记在
     * {@link AppSetting} 里（表里凭空多出来的键不接受写入，避免后台成为通用键值存储）。
     *
     * @throws BizException {@link ErrorCode#NOT_FOUND} 未知键；
     *                      {@link ErrorCode#PARAM_INVALID} 值不合法
     */
    public synchronized Setting update(String key, String rawValue) {
        AppSetting def = AppSetting.find(key).orElseThrow(() -> new BizException(
                ErrorCode.NOT_FOUND, "未知的设置项: " + key));
        // 类型校验 + 词表校验 + 归一化全在 AppSetting 里（一处定义，写入口与后台共用）
        String normalized = def.normalize(rawValue);

        Setting existing = settings.selectById(def.key());
        String before = existing == null ? null : existing.getValue();
        Setting row = existing == null ? def.newSetting() : existing;
        row.setValue(normalized);
        row.setValueType(def.type().name());
        if (row.getDescription() == null || row.getDescription().isBlank()) {
            row.setDescription(def.description());
        }
        row.setUpdatedAt(Timestamps.now());
        if (existing == null) {
            settings.insert(row);
        } else {
            settings.updateById(row);
        }
        invalidate();
        log.info("[settings] {} = {}（原值 {}）", def.key(), normalized,
                before == null ? "（未落库）" : before);
        return row;
    }

    /** 丢掉进程内缓存：下一次读会重新装载（并顺手补种） */
    public void invalidate() {
        cached.clear();
        loaded = false;
    }

    // ------------------------------------------------------------ 内部

    /** 缓存视图；没装载过就先装载（会顺带补种缺项） */
    private Map<String, String> view() {
        if (!loaded) {
            reload();
        }
        return cached;
    }

    private synchronized void reload() {
        if (loaded) {
            return;
        }
        Map<String, String> fresh = new HashMap<>();
        Set<String> existing = new HashSet<>();
        for (Setting row : settings.selectList(null)) {
            if (row.getKey() == null) {
                continue;
            }
            existing.add(row.getKey());
            if (row.getValue() != null) {
                fresh.put(row.getKey(), row.getValue());
            }
        }
        // 自愈：缺的键补上（同一个事务里的写入，测试回滚后不会留下种子）
        int inserted = insertMissing(existing);
        for (AppSetting def : AppSetting.values()) {
            fresh.putIfAbsent(def.key(), def.defaultValue());
        }
        cached.clear();
        cached.putAll(fresh);
        loaded = true;
        if (inserted > 0) {
            log.info("[settings] 首次读取时补入 {} 项默认设置", inserted);
        }
    }

    /** 只在持锁的 {@link #reload()} / {@link #seedMissing()} 里调用 */
    private int insertMissing(Set<String> existing) {
        int inserted = 0;
        for (AppSetting def : AppSetting.values()) {
            if (existing.contains(def.key())) {
                continue;
            }
            settings.insert(def.newSetting());
            existing.add(def.key());
            inserted++;
        }
        return inserted;
    }

    private int fallbackInt(AppSetting def, String raw) {
        log.warn("[settings] {} 的值「{}」不是整数，按默认值 {} 处理",
                def.key(), raw, def.defaultValue());
        return def.defaultInt();
    }

    private long fallbackLong(AppSetting def, String raw) {
        log.warn("[settings] {} 的值「{}」不是整数，按默认值 {} 处理",
                def.key(), raw, def.defaultValue());
        return def.defaultLong();
    }

    /** 后台/排障用：这个键登记过没有 */
    public Optional<AppSetting> describe(String key) {
        return AppSetting.find(key);
    }
}
