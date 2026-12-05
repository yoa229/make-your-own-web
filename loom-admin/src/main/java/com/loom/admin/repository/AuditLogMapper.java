package com.loom.admin.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.loom.admin.model.AdminAuditLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * {@code audit_logs} 表的 MyBatis-Plus Mapper。
 *
 * <p>它<b>就是</b>持久层的全部：没有 Repository 层，写入与查询直接写在
 * {@link com.loom.admin.service.AdminService} 与
 * {@link com.loom.admin.service.AdminCatalogService} 里。
 *
 * <p>表是<b>只追加</b>的：只有 {@code insert} 与按时间倒序的 {@code select}，
 * 没有任何 update / delete 的业务入口。
 *
 * <p>{@code @Mapper} 是必须的：{@code LoomApplication} 在 {@code com.loom} 包下，
 * MyBatis-Plus 的自动扫描按 {@code @SpringBootApplication} 所在包找 {@code @Mapper} 接口。
 */
@Mapper
public interface AuditLogMapper extends BaseMapper<AdminAuditLog> {
}
