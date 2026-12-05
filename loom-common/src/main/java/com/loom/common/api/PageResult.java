package com.loom.common.api;

import java.util.List;
import java.util.function.Function;

/**
 * 分页结果的<b>唯一形状</b>，所有列表类接口共用：
 *
 * <pre>
 * { "items": [...], "total": 123, "page": 0, "size": 20, "pages": 7 }
 * </pre>
 *
 * <h3>为什么是一个 record 而不是每处各写一份</h3>
 * 前端只认这一套字段：{@code items} 是这一页的数据、{@code total} 是<b>过滤后的总行数</b>
 * （不是本页行数），{@code pages} 由 {@code total/size} 算出来 —— 让每处自己算，
 * 迟早会出现"total=0 却有 1 页"这种骗人的分页条。
 *
 * <h3>口径</h3>
 * <ul>
 *   <li>{@code page} 从 <b>0</b> 开始（前端页码直接可用）；MyBatis-Plus 的
 *       {@code Page} 是 1 基的，转换只在 {@link PageQuery#mybatisPage()} 里做一次；</li>
 *   <li>{@code pages = ceil(total/size)}，{@code total=0} 时是 <b>0</b> 而不是 1；</li>
 *   <li>{@code page} 超出范围不是错误：{@code items} 空数组、{@code total/pages} 照常。</li>
 * </ul>
 *
 * <p>{@code items} 不允许是 {@code null}：空列表也要给前端一个可以 {@code forEach} 的数组。
 */
public record PageResult<T>(List<T> items, long total, int page, int size, int pages) {

    public PageResult {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static <T> PageResult<T> of(List<T> items, long total, int page, int size) {
        return new PageResult<>(items, total, page, size, pagesOf(total, size));
    }

    /** 空结果（{@code total=0}、{@code pages=0}），页码与页大小保持调用方给的值 */
    public static <T> PageResult<T> empty(PageQuery query) {
        return of(List.of(), 0L, query.page(), query.size());
    }

    /**
     * 换一种行类型，分页元信息原样保留。
     *
     * <p>典型用法：先按站点分页拿到一批 id，再把 id 补成带主人昵称的视图 ——
     * 分页边界由数据库决定，映射不能再动 {@code total}。
     */
    public <R> PageResult<R> map(Function<? super T, ? extends R> mapper) {
        List<R> mapped = items.stream().<R>map(mapper).toList();
        return of(mapped, total, page, size);
    }

    /** {@code ceil(total/size)}；{@code total<=0} 或 {@code size<=0} 一律 0 页 */
    public static int pagesOf(long total, int size) {
        if (total <= 0 || size <= 0) {
            return 0;
        }
        return (int) ((total + size - 1) / size);
    }
}
