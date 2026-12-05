package com.loom.common.repository;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code List<String>} ↔ 逗号分隔的 {@code VARCHAR}。
 *
 * <p>引擎的 {@code protocols}（{@code "OPENAI,ANTHROPIC"}）与 {@code capabilities}
 * （{@code "long_task,tools,vision"}）在库里是一列逗号分隔的短字符串，
 * 代码里希望直接用 {@code List<String>}。本类负责这两个方向的转换。
 *
 * <p>刻意<b>不加</b> {@code @MappedTypes}：它是给单个字段显式指定的处理器。
 * 一旦注册成全局 handler，会把所有 {@code List} 字段（比如消息的 JSON 事件数组）
 * 也接管过来，那就错了。
 *
 * <p>读取时按逗号切分、去空白、丢空串，所以 {@code NULL} 与空串都得到空列表。
 */
public class CommaListTypeHandler extends BaseTypeHandler<List<String>> {

    private static final String SEPARATOR = ",";

    @Override
    public void setNonNullParameter(
            PreparedStatement ps, int i, List<String> parameter, JdbcType jdbcType
    ) throws SQLException {
        ps.setString(i, String.join(SEPARATOR, parameter));
    }

    @Override
    public List<String> getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return split(rs.getString(columnName));
    }

    @Override
    public List<String> getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return split(rs.getString(columnIndex));
    }

    @Override
    public List<String> getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return split(cs.getString(columnIndex));
    }

    private static List<String> split(String raw) {
        List<String> values = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String part : raw.split(SEPARATOR)) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }
}
