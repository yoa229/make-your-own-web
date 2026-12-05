package com.loom.config;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.loom.common.repository.MybatisPaging;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 持久层插件装配：<b>分页</b>。
 *
 * <p>原本没有任何 {@code MybatisPlusInterceptor}：所有列表接口要么全量返回，
 * 要么用 {@code LIMIT} 硬砍。从"管理员后台 + 网站中心全部改成分页"开始，
 * {@code mapper.selectPage(...)} 依赖的 {@code PaginationInnerInterceptor} 必须存在，
 * 否则分页参数被静默忽略（见 {@link MybatisPaging} 的说明）。
 *
 * <p>方言是 {@code MYSQL}，与 {@code application.yml} 里的 {@code jdbc:mysql://} 对齐；
 * 换库时才需要动这里。装配细节收在 {@link MybatisPaging} 里，
 * 模块测试上下文（看不到本类）复用同一份实现。
 */
@Configuration(proxyBeanMethods = false)
public class MybatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        return MybatisPaging.interceptor();
    }
}
