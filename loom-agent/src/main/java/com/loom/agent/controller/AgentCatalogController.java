package com.loom.agent.controller;

import com.loom.agent.dto.AgentDtos;
import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ModelDef;
import com.loom.agent.service.CatalogService;
import com.loom.common.api.ApiResponse;
import com.loom.user.service.AuthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 引擎与模型目录。登录后可见。
 *
 * <p>注意 {@code models} 字段是<b>推导</b>出来的：引擎支持哪些协议，就能驱动哪些协议的模型。
 * 前端不需要自己算兼容性，也不该维护模型白名单。
 *
 * <p>这里列的是"<b>当前用户能用的</b>"模型：平台模型 + 他自己建的模型（都只含启用的）。
 */
@RestController
@RequestMapping("/api")
public class AgentCatalogController {

    private final CatalogService catalog;
    private final AuthService authService;

    public AgentCatalogController(CatalogService catalog, AuthService authService) {
        this.catalog = catalog;
        this.authService = authService;
    }

    @GetMapping("/agents")
    public ApiResponse<List<AgentDtos.AgentView>> agents() {
        List<ModelDef> models = visibleModels();
        return ApiResponse.ok(catalog.agents().stream()
                .map(agent -> AgentDtos.AgentView.of(agent, compatibleIds(agent, models)))
                .toList());
    }

    /** 某个引擎能驱动的模型（当前用户能用的那些） */
    @GetMapping("/agents/{id}/models")
    public ApiResponse<List<AgentDtos.ModelView>> modelsFor(@PathVariable String id) {
        AgentDef agent = catalog.requireEnabledAgent(id);
        return ApiResponse.ok(visibleModels().stream()
                .filter(model -> catalog.compatible(agent, model))
                .map(AgentDtos.ModelView::of).toList());
    }

    @GetMapping("/models")
    public ApiResponse<List<AgentDtos.ModelView>> models() {
        return ApiResponse.ok(visibleModels().stream().map(AgentDtos.ModelView::of).toList());
    }

    private List<ModelDef> visibleModels() {
        return catalog.visibleModels(authService.requireCurrent().getId());
    }

    private List<String> compatibleIds(AgentDef agent, List<ModelDef> models) {
        return models.stream()
                .filter(model -> catalog.compatible(agent, model))
                .map(ModelDef::getId)
                .toList();
    }
}
