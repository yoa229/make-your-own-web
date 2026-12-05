package com.loom.user.controller;

import com.loom.common.api.ApiResponse;
import com.loom.user.dto.UserDtos;
import com.loom.user.model.User;
import com.loom.user.service.AuthService;
import com.loom.user.service.UserService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前用户的资料。所有接口都要求已登录。
 */
@RestController
@RequestMapping("/api/users/me")
public class UserController {

    private final AuthService authService;
    private final UserService userService;

    public UserController(AuthService authService, UserService userService) {
        this.authService = authService;
        this.userService = userService;
    }

    @GetMapping
    public ApiResponse<UserDtos.UserView> me() {
        User user = authService.requireCurrent();
        return ApiResponse.ok(userService.toView(user));
    }

    @PatchMapping
    public ApiResponse<UserDtos.UserView> updateProfile(
            @Valid @RequestBody UserDtos.UpdateProfileRequest body
    ) {
        User user = authService.requireCurrent();
        return ApiResponse.ok(userService.toView(
                userService.updateProfile(user.getId(), body.nickname())));
    }
}
