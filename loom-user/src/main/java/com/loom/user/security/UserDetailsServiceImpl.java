package com.loom.user.security;

import com.loom.user.model.User;
import com.loom.user.service.UserService;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 给 Spring Security 的认证管理器提供账号数据。
 * <p>
 * 密码为空的用户（例如将来用魔法链接注册的）用一个不可能匹配的占位值，
 * 避免 BCrypt 收到 null。
 */
@Service
public class UserDetailsServiceImpl implements UserDetailsService {

    private final UserService users;

    public UserDetailsServiceImpl(UserService users) {
        this.users = users;
    }

    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        User user = users.byEmail(email)
                .orElseThrow(() -> new UsernameNotFoundException("账号不存在"));
        String password = user.getPasswordHash() == null ? "{noop}!" : user.getPasswordHash();
        return new org.springframework.security.core.userdetails.User(
                user.getEmail(),
                password,
                !user.isSuspended(),
                true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()))
        );
    }
}
