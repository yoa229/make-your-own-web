package com.loom.agent.service;

import com.loom.agent.model.AgentDef;
import com.loom.agent.model.ChatSession;
import com.loom.agent.model.ModelDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 目录变更后的会话自愈。
 *
 * <p>引擎和模型目录现在是<b>管理员可编辑的数据</b>，随时可能改名、停用或删除。
 * 历史会话里如果引用了已不存在、或与新引擎协议不兼容的组合，用户点开就会报错，
 * 而界面上未必有切换入口。
 *
 * <p>所以启动时扫一遍：引用失效的会话自动切到第一个可用组合，并打 WARN 说明改了什么。
 *
 * <p>一条捷径值得说明：没有任何会话时<b>直接返回</b>，连目录都不读。
 * 空的库（例如测试库）就不会因为启动钩子被写进种子数据。
 */
@Component
public class SessionCatalogMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SessionCatalogMigration.class);

    private final SessionService sessions;
    private final CatalogService catalog;

    public SessionCatalogMigration(SessionService sessions, CatalogService catalog) {
        this.sessions = sessions;
        this.catalog = catalog;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<ChatSession> all = sessions.findAll();
        if (all.isEmpty()) {
            return;
        }
        List<AgentDef> agents = catalog.agents();
        if (agents.isEmpty()) {
            return;
        }

        int fixed = 0;
        for (ChatSession session : all) {
            boolean changed = false;

            AgentDef agent = findAgent(session.getAgentId());
            if (agent == null) {
                agent = agents.get(0);
                log.warn("[agent] 会话 {} 引用的引擎「{}」已不存在，切到 {}",
                        session.getId(), session.getAgentId(), agent.getId());
                session.setAgentId(agent.getId());
                changed = true;
            }

            ModelDef model = findModel(session.getModelId());
            if (model == null || !catalog.compatible(agent, model)) {
                ModelDef fallback = catalog.modelsFor(agent.getId()).stream().findFirst().orElse(null);
                if (fallback != null) {
                    log.warn("[agent] 会话 {} 的模型「{}」与引擎 {} 不兼容或已下线，切到 {}",
                            session.getId(), session.getModelId(), agent.getId(), fallback.getId());
                    session.setModelId(fallback.getId());
                    changed = true;
                }
            }

            if (changed) {
                sessions.reassign(session.getId(), session.getAgentId(), session.getModelId());
                fixed++;
            }
        }
        if (fixed > 0) {
            log.warn("[agent] 共修正 {} 个会话的引擎/模型引用", fixed);
        }
    }

    private AgentDef findAgent(String agentId) {
        if (agentId == null) {
            return null;
        }
        return catalog.agents().stream()
                .filter(a -> agentId.equals(a.getId()))
                .findFirst().orElse(null);
    }

    private ModelDef findModel(String modelId) {
        if (modelId == null) {
            return null;
        }
        return catalog.models().stream()
                .filter(m -> modelId.equals(m.getId()))
                .findFirst().orElse(null);
    }
}
