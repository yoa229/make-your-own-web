package com.loom.common.repository;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.loom.common.api.PageQuery;

/**
 * MyBatis-Plus 分页插件的<b>唯一装配口径</b>。
 *
 * <h3>为什么必须有它</h3>
 * {@code mapper.selectPage(new Page<>(..), wrapper)} 本身只是把 {@code Page} 当参数传进
 * Mapper 方法；<b>没有</b> {@link PaginationInnerInterceptor} 时它既不拼
 * {@code LIMIT}，也不回填 {@code total} —— 表现是"分页参数被静默忽略，全表返回"。
 * 所以装配与查询必须成对出现，缺一个都是 bug。
 *
 * <h3>为什么写成静态工厂</h3>
 * 生产由 {@code loom-boot} 的配置类注册这个 Bean；各模块的测试上下文（{@code @SpringBootTest}
 * 只扫自己的包，看不到 {@code loom-boot}）用同一份实现注册，保证"测试里分页的行为 =
 * 生产里分页的行为"。两处各写一份 {@code new PaginationInnerInterceptor(...)} 迟早会漂。
 *
 * <h3>三个明确的口径</h3>
 * <ul>
 *   <li>{@link DbType#MYSQL}：生产与测试都是 MySQL，方言写死比探测可靠；</li>
 *   <li>{@code overflow = false}：页码超出范围时<b>返回空页</b>，不回退到第 1 页
 *       —— 契约要求"page 越界返回空 items，不报错"；</li>
 *   <li>{@code maxLimit = }{@link PageQuery#MAX_SIZE}：即使某个接口漏了参数夹紧，
 *       插件这一层也会把页大小压到 100，不会因为 {@code ?size=999999} 把库拉爆。</li>
 * </ul>
 */
public final class MybatisPaging {

    private MybatisPaging() {
    }

    /** 装配好的分页拦截器（交给 Spring 作为 {@code Interceptor} Bean 注册） */
    public static MybatisPlusInterceptor interceptor() {
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setOverflow(false);
        pagination.setMaxLimit((long) PageQuery.MAX_SIZE);

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(pagination);
        return interceptor;
    }
}
