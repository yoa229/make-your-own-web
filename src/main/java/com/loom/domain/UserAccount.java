package com.loom.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "app_users")
@Getter
@Setter
@NoArgsConstructor
public class UserAccount {
    @Id
    private String id;

    @Column(nullable = false, unique = true)
    private String email;

    @Column(name = "password_hash")
    private String passwordHash;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String handle;

    @Column(nullable = false)
    private String initial;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role = Role.USER;

    @Column(nullable = false)
    private int siteLimit = 2;

    @Column(nullable = false)
    private boolean suspended = false;

    @Column(nullable = false)
    private int sessionVersion = 0;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    public enum Role { USER, ADMIN }
}
