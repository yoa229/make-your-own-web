package com.loom.common.api;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import java.util.List;
import java.util.function.Function;

/**
 * 分页请求参数（{@code page} / {@code size}）的<b>唯一归一化入口</b>。
 *
 * <p>HTTP 查询串是用户直接能改的输入，所以"夹紧"必须只有一处：
 * <ul>
 *   <li>{@code page} 缺失或为负 → {@code 0}（页码从 0 开始）；</li>
 *   <li>{@code size} 缺失 → {@value #DEFAULT_SIZE}；</li>
 *   <li>{@code size < 1} → {@code 1}；{@code size > }{@value #MAX_SIZE} → {@value #MAX_SIZE}
 *       （一次最多 100 行，防止 {@code ?size=999999} 把库和内存一起拉爆）；</li>
 *   <li>{@code page} 超出范围<b>不是</b>错误：数据库返回空页，{@code total/pages} 照常。</li>
 * </ul>
 *
 * <h3>0 基 vs 1 基</h3>
 * 对外（前端契约）是 0 基；MyBatis-Plus 的 {@link Page} 是 1 基。
 * 两个世界的换算只发生在 {@link #mybatisPage()} 里，别在业务代码里再 {@code +1}。
 *
 * <p>拿 {@link IPage} 之后统一用 {@link #result(IPage)} / {@link #result(IPage, Function)}
 * 转成 {@link PageResult}：{@code total} 用分页插件给出的真实总数，
 * <b>不要</b>写成 {@code records.size()}（那是本页行数，永远 ≤ size）。
 */
public record PageQuery(int page, int size) {

    /** 默认页大小 */
    public static final int DEFAULT_SIZE = 20;

    /** 页大小硬上限 */
    public static final int MAX_SIZE = 100;

    /** 把 HTTP 传来的原始参数夹成合法值；{@code null} 按默认处理 */
    public static PageQuery of(Integer page, Integer size) {
        int pageNo = page == null || page < 0 ? 0 : page;
        int pageSize = size == null ? DEFAULT_SIZE : size;
        pageSize = Math.min(Math.max(pageSize, 1), MAX_SIZE);
        return new PageQuery(pageNo, pageSize);
    }

    /** 交给 MyBatis-Plus 分页插件的 1 基页码（{@code page + 1}） */
    public <T> Page<T> mybatisPage() {
        return new Page<>(page + 1L, size);
    }

    /** 分页查询结果 → {@link PageResult}（行类型不变） */
    public <T> PageResult<T> result(IPage<T> source) {
        return result(source.getRecords(), source.getTotal());
    }

    /** 分页查询结果 → {@link PageResult}（顺带把实体映射成视图） */
    public <T, R> PageResult<R> result(IPage<T> source, Function<? super T, ? extends R> mapper) {
        List<R> items = source.getRecords().stream().<R>map(mapper).toList();
        return result(items, source.getTotal());
    }

    /** 已经拿到行与总数时的组装口（总数来自分页插件，不是 {@code items.size()}） */
    public <T> PageResult<T> result(List<T> items, long total) {
        return PageResult.of(items, total, page, size);
    }
}
