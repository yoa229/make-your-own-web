package com.loom.web;

import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.service.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class BootstrapController {
    private final AuthService authService;
    private final CatalogService catalog;
    private final SiteService sites;
    private final SessionService sessions;
    private final ViewService views;

    public BootstrapController(
            AuthService authService, CatalogService catalog, SiteService sites,
            SessionService sessions, ViewService views
    ) {
        this.authService = authService;
        this.catalog = catalog;
        this.sites = sites;
        this.sessions = sessions;
        this.views = views;
    }

    @GetMapping("/bootstrap")
    public Dtos.BootstrapView bootstrap(Authentication authentication) {
        UserAccount user = authService.requireAccount(authentication);
        return new Dtos.BootstrapView(
                authService.toView(user),
                catalog.agents(),
                catalog.models(),
                sites.mine(user),
                sites.publicSites(),
                sessions.list(user),
                views.quota(user),
                views.stats()
        );
    }
}
