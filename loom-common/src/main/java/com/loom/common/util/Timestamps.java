package com.loom.common.util;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 给<b>追加型记录</b>用的时间戳来源：同一进程内严格递增。
 *
 * <h3>为什么不能直接用 {@link Instant#now()}</h3>
 * 落库的时间列是 {@code DATETIME(3)}，只保留到毫秒；而 JVM 的挂钟粒度通常比 1ms 粗得多
 * （Windows 上实测连续一万次 {@code Instant.now()} 全都落在同一毫秒）。
 * 结果是"同一时刻"写入的多条记录在库里 {@code created_at} 完全相同，
 * 于是「最新在前」这类排序退化成随机 —— 审计日志、部署记录、API Key 列表都靠它排序。
 *
 * <h3>做法</h3>
 * 记住上一次发出的毫秒值，新值至少是它 +1ms。于是：
 * <ul>
 *   <li>同一进程内连续取到的 {@link Instant} <b>严格递增</b>，
 *       按时间排序等价于按写入顺序排序；</li>
 *   <li>偏差有限：只有"同一毫秒内写了多条"时才会顺延，最多领先真实时间几毫秒。</li>
 * </ul>
 *
 * <p>多实例部署下这个保证不成立（各进程各算各的）—— 那种场景要靠数据库列
 * （自增 / 时间+主键）兜底，本类不试图解决。
 *
 * <p><b>不要</b>用它度量耗时（它不是墙钟），也不要拿它跟外部服务的真实时间比较。
 */
public final class Timestamps {

    /** 上一次发出的毫秒时间戳 */
    private static final AtomicLong LAST_MILLIS = new AtomicLong();

    private Timestamps() {
    }

    /**
     * 严格递增的"现在"，精度到毫秒。
     *
     * @return 不早于上一次返回值的下 1ms 之上的瞬间
     */
    public static Instant now() {
        while (true) {
            long previous = LAST_MILLIS.get();
            long candidate = Math.max(System.currentTimeMillis(), previous + 1);
            if (LAST_MILLIS.compareAndSet(previous, candidate)) {
                return Instant.ofEpochMilli(candidate);
            }
        }
    }
}
