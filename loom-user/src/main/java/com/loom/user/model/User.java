package com.loom.user.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.loom.common.repository.Identifiable;
import com.loom.common.repository.InstantTypeHandler;
import com.loom.common.util.Timestamps;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 用户。落地在 {@code users} 表。
 *
 * <p>字段与列一一对应：驼峰 ↔ 下划线由
 * {@code mybatis-plus.configuration.map-underscore-to-camel-case} 自动转，
 * 所以只有<b>需要覆盖</b>的地方才写 {@link TableField}。
 *
 * <p>{@code autoResultMap = true} 是为了让 {@link InstantTypeHandler} 在
 * <b>查询</b>时也生效 —— 只写 {@code @TableField(typeHandler = ...)} 的话，
 * 它只作用于 insert/update（参数设置），SELECT 仍然走数据库默认的类型处理。
 */
@Data
@NoArgsConstructor
@TableName(value = "users", autoResultMap = true)
public class User implements Identifiable {

    /** 业务主键（{@code u_} 前缀），由 {@code IdGen} 生成，不用数据库自增 */
    @TableId(type = IdType.INPUT)
    private String id;

    /** 小写存储，唯一（{@code uk_users_email}） */
    private String email;

    /** BCrypt 哈希；魔法链接注册的用户可为空 */
    private String passwordHash;

    /**
     * 昵称 / 显示名（{@code users.nickname}）。
     * <p>列名就叫 {@code nickname}：它是给人看的名字，不承担唯一性。
     * 历史上这一列叫 {@code name}，容易和"账号标识"混淆，已改名。
     */
    private String nickname;

    /**
     * 账号标识（{@code users.username}），例如 {@code lin}，用于卡片署名。
     * <p><b>可空、也<b>不是</b>唯一键</b>：登录仍然只认 {@code email}
     * （{@code uk_users_email}）。它的唯一职责是展示，不参与任何鉴权判断。
     */
    private String username;

    /** 头像首字母 */
    private String initial;

    private Role role = Role.USER;

    /** 站点配额 */
    private int siteLimit = 2;

    /**
     * 该用户在<b>单个平台模型</b>上的 token 额度（{@code users.quota_limit}）。
     *
     * <h3>★ 它覆盖的只是「额度取自哪里」，不是「还剩多少」</h3>
     * <ul>
     *   <li>{@code null} = 用全平台默认值（{@code app_settings} 的
     *       {@code free-token-quota}，默认 50 万）；</li>
     *   <li>非 {@code null} = 这个用户的专属额度，管理员在后台给他"开小灶"。</li>
     * </ul>
     * 已用量<b>永远</b>从 {@code model_usage.tokens_used} 推（那是只追加的累计事实），
     * 所以「加额度」= 改这一列，「这个月谁用得多」= 查那张表，两件事互不影响。
     *
     * <p>口径是「每个平台模型一份」——与 {@code model_usage} 按
     * {@code (user_id, model_id)} 记账的口径一致，不是"所有模型加起来的总量"。
     */
    private Long quotaLimit;

    private boolean suspended = false;

    /**
     * 会话版本号。登录时写进 session，每个请求比对；
     * 管理员"强制下线"或"封禁"时 +1，被下线用户的下一个请求立刻失效。
     */
    private int sessionVersion = 0;

    /**
     * 创建时间。库里是 {@code DATETIME(3)}，按 <b>UTC</b> 存取。
     * 显式声明 typeHandler，不依赖全局的 {@code type-handlers-package} 配置。
     *
     * <p>默认值用 {@link Timestamps#now()}（同一进程内严格递增）而不是
     * {@code Instant.now()}：毫秒精度下"同一时刻创建"的用户按时间排序不稳定。
     */
    @TableField(typeHandler = InstantTypeHandler.class)
    private Instant createdAt = Timestamps.now();

    /**
     * 派生属性，<b>不是列</b>。
     * <p>
     * 不用加 {@code @TableField(exist = false)}：MyBatis-Plus 只映射<b>字段</b>，
     * 而 {@code isAdmin()} 是方法，扫描时根本看不到它；
     * 而且 {@code @TableField} 的 {@code @Target} 只有 {@code FIELD} 和
     * {@code ANNOTATION_TYPE}，标在方法上无法编译。
     * <p>
     * 保留 {@link JsonIgnore}：REST 视图虽然走 {@code UserView}，但实体偶尔会被
     * 直接序列化（日志、调试接口）。Lombok 生成的 {@code isAdmin()} 会被 Jackson
     * 当成一个叫 {@code admin} 的可写属性。
     */
    @JsonIgnore
    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
