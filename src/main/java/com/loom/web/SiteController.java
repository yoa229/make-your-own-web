package com.loom.web;

import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/sites")
public class SiteController {
    private final AuthService authService;
    private final SiteService sites;
    private final GitService git;
    private final StaticFileService files;
    private final WorkspaceService workspace;

    public SiteController(
            AuthService authService, SiteService sites, GitService git,
            StaticFileService files, WorkspaceService workspace
    ) {
        this.authService = authService;
        this.sites = sites;
        this.git = git;
        this.files = files;
        this.workspace = workspace;
    }

    @GetMapping
    public List<Dtos.SiteView> list(Authentication auth) {
        return sites.mine(authService.requireAccount(auth));
    }

    @PostMapping
    public SiteService.Created create(
            @Valid @RequestBody Dtos.CreateSiteRequest body,
            Authentication auth
    ) {
        return sites.create(authService.requireAccount(auth), body);
    }

    @GetMapping("/{id}")
    public Dtos.SiteView get(@PathVariable String id, Authentication auth) {
        return sites.view(authService.requireAccount(auth), id);
    }

    @PatchMapping("/{id}")
    public Dtos.SiteView update(
            @PathVariable String id,
            @RequestBody Dtos.UpdateSiteRequest body,
            Authentication auth
    ) {
        return sites.update(authService.requireAccount(auth), id, body);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable String id, Authentication auth) {
        sites.delete(authService.requireAccount(auth), id);
    }

    @PostMapping("/{id}/publish")
    public Dtos.SiteView publish(@PathVariable String id, Authentication auth) {
        return sites.publish(authService.requireAccount(auth), id);
    }

    @PostMapping("/{id}/unpublish")
    public Dtos.SiteView unpublish(@PathVariable String id, Authentication auth) {
        return sites.unpublish(authService.requireAccount(auth), id);
    }

    @GetMapping("/{id}/checkpoints")
    public List<Dtos.GitCommitView> checkpoints(@PathVariable String id, Authentication auth) {
        UserAccount owner = authService.requireAccount(auth);
        sites.owned(owner, id);
        return git.log(id);
    }

    @PostMapping("/{id}/rollback")
    public List<Dtos.GitCommitView> rollback(
            @PathVariable String id,
            @Valid @RequestBody Dtos.RollbackRequest body,
            Authentication auth
    ) {
        UserAccount owner = authService.requireAccount(auth);
        sites.owned(owner, id);
        git.rollback(id, body.sha());
        workspace.copyPublicToPreview(id);
        return git.log(id);
    }

    @GetMapping({"/{id}/preview", "/{id}/preview/**"})
    public void preview(
            @PathVariable String id,
            Authentication auth,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        sites.owned(authService.requireAccount(auth), id);
        files.servePreview(id, previewPath(request, id), response);
    }

    private String previewPath(HttpServletRequest request, String id) {
        String prefix = "/api/sites/" + id + "/preview/";
        String uri = request.getRequestURI();
        if (uri.equals("/api/sites/" + id + "/preview")) return "index.html";
        return uri.startsWith(prefix) ? uri.substring(prefix.length()) : "index.html";
    }
}
