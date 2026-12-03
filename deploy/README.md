# Docker Compose（WSL2 后续）

当前本机没有 Docker，未执行验证。等 WSL2 + Docker 就绪后：

```powershell
# 1. 构建前端 + 后端 jar
powershell -ExecutionPolicy Bypass -File .\scripts\build.ps1

# 2. 启动 app + mysql
docker compose -f deploy\compose.yaml up -d --build
```

打开：`http://127.0.0.1:8088`

数据库：

- MySQL 8.4，库名 `loom`，用户 `loom`，默认密码 `loom`。
- 可用 `LOOM_DB_PASSWORD`、`LOOM_DB_ROOT_PASSWORD` 覆盖。
- 数据在 Docker volume `loom_mysql-data`。
- 用户站点工作区/Git 在 `loom_loom-data`。

## 还没包含

- Nginx 的 `sslip.io` Host 路由（公开站点 / 私有签名预览）。
- Agent Runner 容器与真实 DSH / Claude Code。
- 生产 TLS、备份、对象存储。

这些在 Phase 0 验证通过后接入。
