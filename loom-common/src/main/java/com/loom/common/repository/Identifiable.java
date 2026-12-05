package com.loom.common.repository;

/**
 * 有业务主键的实体。
 *
 * <p>全平台的 id 都由业务生成并带前缀（{@code u_ / site_ / ses_ / k_ ...}），
 * 不依赖数据库自增，这样换库、分库、迁移时都不会丢关联关系。
 */
public interface Identifiable {

    String getId();

    void setId(String id);
}
