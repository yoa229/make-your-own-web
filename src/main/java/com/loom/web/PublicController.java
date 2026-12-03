package com.loom.web;

import com.loom.domain.Site;
import com.loom.dto.Dtos;
import com.loom.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
public class PublicController {
    private final SiteService sites;
    private final StaticFileService files;
    private final ViewService views;
    private final AuthService authService;

    public PublicController(SiteService sites, StaticFileService files, ViewService views, AuthService authService) {
        this.sites = sites;
        this.files = files;
        this.views = views;
        this.authService = authService;
    }

    @GetMapping("/api/public/center")
    public Map<String, Object> center() {
        List<Dtos.SiteView> publicSites = sites.publicSites();
        return Map.of("sites", publicSites, "stats", views.stats());
    }

    @GetMapping("/s/{slug}")
    public void siteRoot(@PathVariable String slug, HttpServletResponse response) throws IOException {
        response.sendRedirect("/s/" + slug + "/");
    }

    @GetMapping({"/s/{slug}/", "/s/{slug}/**"})
    public void site(
            @PathVariable String slug,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        Site site = sites.publicBySlug(slug);
        String prefix = "/s/" + slug + "/";
        String uri = request.getRequestURI();
        String path = uri.startsWith(prefix) ? uri.substring(prefix.length()) : "index.html";
        if (path.isBlank()) {
            sites.registerVisit(site.getId());
        }
        files.servePublic(site.getId(), path, response);
    }
}
