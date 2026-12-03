package com.loom.web;

import com.loom.domain.UserAccount;
import com.loom.dto.Dtos;
import com.loom.service.*;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/sessions")
public class SessionController {
    private final AuthService authService;
    private final SessionService sessions;
    private final AgentRunService agentRuns;

    public SessionController(AuthService authService, SessionService sessions, AgentRunService agentRuns) {
        this.authService = authService;
        this.sessions = sessions;
        this.agentRuns = agentRuns;
    }

    @GetMapping
    public List<Dtos.SessionView> list(Authentication auth) {
        return sessions.list(authService.requireAccount(auth));
    }

    @GetMapping("/{id}")
    public Dtos.SessionView get(@PathVariable String id, Authentication auth) {
        return sessions.get(authService.requireAccount(auth), id);
    }

    @PatchMapping("/{id}")
    public Dtos.SessionView configure(
            @PathVariable String id,
            @RequestBody Dtos.UpdateSessionRequest body,
            Authentication auth
    ) {
        return sessions.configure(authService.requireAccount(auth), id, body);
    }

    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(
            @PathVariable String id,
            @Valid @RequestBody Dtos.SendMessageRequest body,
            Authentication auth
    ) {
        UserAccount owner = authService.requireAccount(auth);
        return agentRuns.run(owner, id, body.content());
    }
}
