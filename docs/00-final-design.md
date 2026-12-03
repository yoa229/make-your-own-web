# 00 · 最终设计方案（先看这篇）

- 版本：v1.0（已确认）
- 日期：2026-12-03
- 定位：**当前唯一需要看的方案。** 其余文档是背景与细节；与本文冲突时，以本文为准。
- 核心变化：放弃“每站端口 / 每站容器 / 8090 预览”，改为 **单端口 + 免费通配 DNS + Host 路由**。

---

## 1. 一句话

**一个人的 Agent 造站工坊：左边聊天，右边实时预览；Agent 停下自动 Git 存档；发布后得到一个独立网址；公开进作品目录，私有只有自己能看。**

视觉：纸张底色、墨绿、荧光绿、编辑排版。不是通用建站器，也不是大平台。

---

## 2. URL 与路由

不买域名，使用 `sslip.io` 的免费通配 DNS。所有子域都解析到你的服务器 IP。

```text
控制面：    http://app.203.0.113.10.sslip.io
公开站点：  http://mori.203.0.113.10.sslip.io
私有预览：  http://p-8f3a1c9d.203.0.113.10.sslip.io
```

- **只开 80 端口**，Nginx 按 `Host` 路由。
- 没有每站端口，没有端口数量上限。
- 每个站点独立 Host = 独立 origin；控制面 Cookie 不会发给用户站点。
- 私有预览 Host 带短时签名 token，绑定 `userId + siteId + 过期时间`，默认 30 分钟。
- 公开站点 slug 全局唯一，作为子域；私有预览使用 `p-<token>`。
- 未来买域名：换成 `*.yourdomain.com`，站点数据/版本/Git 不变。

代价：

- 依赖 `sslip.io`；它挂了网址会失效。
- 无 HTTPS；控制面建议只走 VPN/内网，或后续给 `app.*` 加免费 DDNS + TLS。
- 私有预览是“短时签名链接”，拿到链接的人在过期前可看；够用，但不是强身份绑定。

---

## 3. 四个容器

```text
nginx    :80   Host 路由：控制面 + 公开站点 + 私有预览
app            Spring Boot：账号、站点、会话、模型网关、管理 API
runner         Worker + Docker：Agent、Git、预览构建、Nginx reload
mysql          MySQL 8
```

Agent 容器是临时启动的，不常驻。

```text
浏览器
  │
  ▼
Nginx :80
  ├── app.<IP>.sslip.io        → Vue + /api
  ├── <slug>.<IP>.sslip.io     → /var/lib/loom/sites/<id>/public（只读）
  └── p-<token>.<IP>.sslip.io  → 私有预览（app 校验 token + X-Accel-Redirect）

app ──► MySQL
app ──► runner（内部）
runner ──► Docker（只跑 Agent、reload Nginx）
runner ──► Git 仓库 / 工作区 / 预览产物
```

### 为什么不是每站一个容器

- 静态站点，不需要每站 Nginx。
- 每站容器要多出 Provisioner、Compose 项目、端口编排、清理；代码和运维重 2–3 倍。
- 共享 Nginx 通过独立 server block/root、只读产物、禁用 symlink、无服务端代码来隔离。
- 以后真做动态站点，再把 `SiteRuntime` 换成每站容器；不影响现在的数据模型。

---

## 4. 公开站点与私有预览

### 公开

```text
用户点“公开”
  → 检查 Agent 无运行
  → 有未提交变更先 Git commit
  → 生成产物，扫描
  → 写 Nginx server block：
      server_name mori.203.0.113.10.sslip.io;
      root /var/lib/loom/sites/<id>/current/public;
  → runner reload Nginx
  → 健康检查
  → 写 public_listings，进网站中心
```

### 私有

- 不写公开 server block，不出现在网站中心。
- 生成 `p-<token>.<IP>.sslip.io` 链接，`token` 30 分钟过期。
- Nginx 把请求交给 app 校验；通过后 `X-Accel-Redirect` 到内部预览目录。
- 其他人没有有效 token 就是 401/403。

---

## 5. 功能范围

### V1 做

- 邮箱密码注册 + 邮箱魔法链接。
- 2 站限额；公开/私有；删除/恢复。
- DSH + Claude Code；会话；流式；停止；继续。
- 右侧实时预览。
- 图片识图（仅视觉模型）；自动上下文压缩。
- Git 自动提交、时间线、回滚。
- OpenAI / Anthropic 两种协议；平台 Key + BYOK；免费额度。
- 网站中心；举报；管理员强制下线、查看会话（需原因 + 审计）、风险标记。
- 4 容器 Docker Compose 部署。

### V1 不做

- 用户站点后端/数据库。
- 自定义域名、HTTPS（控制面可后续加）。
- 支付/商业化。
- 团队协作、可视化编辑器。
- 每站独立容器（V1 不需要）。

---

## 6. 100 元/月预算

| 项 | 方案 | 月成本 |
| --- | --- | --- |
| VPS | 2C4G / 40GB+ / 固定公网 IP | 50–80 元 |
| 模型 | 免费额度只给 DeepSeek 类便宜模型 | 5–15 元 |
| DNS | `sslip.io` 免费 | 0 |
| 邮件 | 现有 SMTP / 免费额度 | 0 |
| 合计 |  | **约 60–95 元** |

- 平台免费额度只覆盖 OpenAI 协议的便宜模型。
- Claude Code 走 Anthropic 协议，默认用户自带 Key。
- 同时只跑 1 个 Agent；2C4G 够用。

---

## 7. Phase 0 只验证 5 件事

1. `sslip.io` 子域解析 + Nginx Host 路由。
2. 公开站点、私有签名预览、Nginx reload。
3. DSH / Claude Code headless + 沙箱 + 取消。
4. Git 自动提交 + 回滚。
5. Model Gateway：OpenAI/Anthropic、平台 Key/BYOK、额度。

通过后再写业务代码。当前第一阻塞项：**Docker 环境和公网服务器**。

---

## 8. 需要你提供

- 一台 2C4G 以上 Linux VPS，固定公网 IP，能装 Docker。
- 能开放 80 端口（若 80 被封，可用 8080，URL 加端口）。
- 一个 SMTP 账号。
- 一个 DeepSeek 类 API Key（平台免费额度）。
- 控制面是否只走 VPN/内网（建议是）。
