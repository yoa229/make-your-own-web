package com.loom.web;

import com.loom.dto.Dtos;
import com.loom.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken());
    }

    @GetMapping("/me")
    public ResponseEntity<Dtos.UserView> me(Authentication authentication) {
        Dtos.UserView user = authService.current(authentication);
        return user == null ? ResponseEntity.status(HttpStatus.UNAUTHORIZED).build() : ResponseEntity.ok(user);
    }

    @PostMapping("/login")
    public Dtos.AuthResponse login(
            @Valid @RequestBody Dtos.LoginRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return new Dtos.AuthResponse(authService.login(body.email(), body.password(), request, response), true);
    }

    @PostMapping("/register")
    public Dtos.AuthResponse register(
            @Valid @RequestBody Dtos.RegisterRequest body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return new Dtos.AuthResponse(
                authService.register(body.email(), body.password(), body.name(), request, response), true);
    }

    @PostMapping("/demo")
    public Dtos.AuthResponse demo(HttpServletRequest request, HttpServletResponse response) {
        return new Dtos.AuthResponse(authService.demo(request, response), true);
    }

    @PostMapping("/logout")
    public Map<String, Boolean> logout(HttpServletRequest request, HttpServletResponse response) {
        authService.logout(request, response);
        return Map.of("ok", true);
    }

    @PostMapping("/magic-link")
    public Dtos.MagicLinkResponse magicLink(@Valid @RequestBody Dtos.MagicLinkRequest body) {
        return new Dtos.MagicLinkResponse(true, authService.issueMagicLink(body.email()));
    }

    @PostMapping("/magic-link/consume")
    public Dtos.AuthResponse consume(
            @RequestBody Map<String, String> body,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        return new Dtos.AuthResponse(authService.consumeMagicLink(body.get("token"), request, response), true);
    }
}
