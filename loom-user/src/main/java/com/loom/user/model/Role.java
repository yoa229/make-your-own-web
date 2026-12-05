package com.loom.user.model;

/**
 * 用户角色。
 * <p>
 * 管理员不是独立实体，而是用户身上的一个权限维度 —— 同一个人可以既是创作者又是管理员。
 */
public enum Role {
    USER,
    ADMIN
}
