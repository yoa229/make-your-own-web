package com.loom.config;

import com.loom.common.config.LoomProperties;
import com.loom.common.workspace.StoreLock;
import com.loom.common.workspace.WorkspaceStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 启动时锁定数据目录，防止两个实例同时写同一份站点工作区 / 发布产物造成数据丢失。
 *
 * <p>持久化已经搬到 MySQL，多实例写库由数据库事务兜底；但<b>文件</b>部分
 * （站点源码、Git 仓库、{@code deploy/s/} 产物）仍然靠"单进程 + 目录锁"保证一致性，
 * 跨进程没有任何互斥机制，所以这把锁是必须的。拿不到锁直接拒绝启动，
 * 而不是带着风险继续跑。
 */
@Component
public class DataDirectoryLock {

    private static final Logger log = LoggerFactory.getLogger(DataDirectoryLock.class);

    private final WorkspaceStore workspace;
    private StoreLock lock;

    public DataDirectoryLock(WorkspaceStore workspace, LoomProperties properties) {
        this.workspace = workspace;
        log.info("[boot] 数据目录 = {}", workspace.dataRoot());
        if (!properties.hasSecretKey()) {
            log.warn("[boot] 未配置 LOOM_SECRET_KEY，API Key 加密主密钥将自动生成到数据目录");
        }
    }

    @PostConstruct
    void lock() {
        this.lock = StoreLock.acquire(workspace.dataRoot());
    }

    @PreDestroy
    void release() {
        if (lock != null) {
            lock.close();
        }
    }
}
