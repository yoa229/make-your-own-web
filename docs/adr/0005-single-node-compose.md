# ADR-0005 · 单节点 Compose 起步，保留演进路径

> **v0.2 补充**：控制面使用 Nginx `:8080`，公开站点 `IP:端口`，私有预览 `:8090`；去掉 Traefik/Redis/MinIO，改为 MySQL + 本地文件卷。见 [v0.2 变更](../08-v0.2-revisions.md)。

- 状态：已接受（设计阶段；v0.2 修订）
- 日期：2026-12-03
- 决策者：架构、运维
- 关联：[架构](../03-system-architecture.md) · [交付计划](../07-roadmap-and-delivery.md)

## 背景

需求明确要求 Docker Compose 部署平台与用户站点。Docker Compose 适合单节点，但不提供多节点调度、自动扩缩容、故障迁移与高可用。

产品需要从 MVP 起步，不能一开始就引入 Kubernetes 的复杂度；同时不能把架构锁死在单机。

## 决策

**V1 使用单节点 Docker Compose 部署控制面，站点使用每站独立 Compose 项目。**

- 控制面：Nginx、Vue Web、API、Worker、Provisioner、Preview Gateway、MySQL、本地文件卷。
- 站点：Provisioner 生成/启动独立 Compose 项目。
- 单节点故障时整体不可用；通过备份、恢复演练、状态页降低影响。
- 领域模型、API、URL、版本模型不依赖 Compose。
- Provisioner 是唯一与 Docker 交互的组件，未来可替换为 K8s/Nomad 调度器。

## 后果

正面：

- 交付快、依赖少、私有化简单。
- 符合用户明确要求。
- 后续演进不需要改产品模型与用户 URL。

负面：

- 无 HA；单节点故障影响控制面与站点。
- 扩容需要手工/半自动分片。
- Compose 不是调度器，容器编排能力有限。
- 升级可能有短暂停机。

## 演进路径

| 阶段 | 触发 | 动作 |
| --- | --- | --- |
| V1.5 | API/构建瓶颈 | API 多副本、Worker 独立、共享 PG/Redis/S3 |
| V2 | 站点 > 2,000 或需要 HA | 多节点 runtime + 调度器；控制面保持容器化 |
| V3 | 强隔离/商用规模 | Kubernetes/Nomad + gVisor/Kata/Firecracker |

## 约束

- 不在控制面内假设“单机”而写出不可迁移逻辑；状态全部在 PG/S3。
- Provisioner 是端口/适配器，不把 Docker API 泄漏到领域层。
- 站点 URL 与版本模型稳定；迁移不影响用户。
- 备份/恢复与容量阈值必须在 V1 就绪。

## 备选方案

1. **直接 Kubernetes**：能力过剩，交付慢，不符合用户当前要求。
2. **单进程 + 共享 Nginx**：更简单，但隔离与独立生命周期不足。
3. **云托管容器服务**：供应商锁定，私有化困难。

## 复核条件

- 控制面可用性要求 > 99.5%；
- 站点规模超过单节点容量；
- 需要多区域/数据驻留；
- 安全评审要求强隔离运行时。
