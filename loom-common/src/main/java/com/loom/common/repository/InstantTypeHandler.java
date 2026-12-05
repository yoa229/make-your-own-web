package com.loom.common.repository;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;

/**
 * {@code Instant} ↔ MySQL {@code DATETIME(3)}。
 *
 * <p>数据库里统一存 <b>UTC</b> 时间，读写都走 {@link Timestamp#toInstant()} /
 * {@link Timestamp#from(Instant)}，不做任何本地时区换算。
 * 这样同一份数据在不同时区的机器上读出来是同一个瞬间，
 * 展示层要本地化时再转（前端做）。
 *
 * <p>在 {@code application.yml} 里用
 * {@code mybatis-plus.type-handlers-package} 全局注册，实体字段不用逐个标注。
 */
@MappedTypes(Instant.class)
public class InstantTypeHandler extends BaseTypeHandler<Instant> {

    @Override
    public void setNonNullParameter(
            PreparedStatement ps, int i, Instant parameter, JdbcType jdbcType
    ) throws SQLException {
        ps.setTimestamp(i, Timestamp.from(parameter));
    }

    @Override
    public Instant getNullableResult(ResultSet rs, String columnName) throws SQLException {
        Timestamp value = rs.getTimestamp(columnName);
        return value == null ? null : value.toInstant();
    }

    @Override
    public Instant getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        Timestamp value = rs.getTimestamp(columnIndex);
        return value == null ? null : value.toInstant();
    }

    @Override
    public Instant getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        Timestamp value = cs.getTimestamp(columnIndex);
        return value == null ? null : value.toInstant();
    }
}
