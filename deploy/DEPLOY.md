# 织站 / Loom —— Docker Compose 部署手册

> **目标机器**：`8.138.163.168`（2 核 4G，Ubuntu/Debian，已装 git，**没有** Java / Node / Docker）
>
> 这份手册是**照着敲**的：每一节都有可复制的命令，以及"敲完应该看到什么"。
> 全部命令默认以 `root`（或 `sudo`）在服务器上执行，工作目录 `cd /opt/loom`。
>
> 交付物都在仓库里，位置如下（`docker compose` 必须在**仓库根目录**执行）：

| 文件 | 作用 |
| --- | --- |
| `Dockerfile` | 后端多阶段构建：`maven` 编译 → `eclipse-temurin:21-jre` 运行 |
| `docker-compose.yml` | 三个服务：`mysql` / `loom` / `nginx`（**就在仓库根目录**） |
| `.env.example` | 环境变量模板（密码、主密钥、演示账号、时区） |
| `.dockerignore` | 构建上下文排除清单（`target/`、`node_modules/`、`loom-data/`…） |
| `frontend/Dockerfile` | 只产 `dist` 的前端构建镜像（真正部署走下面这个） |
| `deploy/nginx/Dockerfile` | 前端 `dist` + Nginx 一个镜像 |
| `deploy/nginx/nginx.docker.conf` | **容器版** Nginx 配置（开发版 `nginx.conf` 保持不动） |
| `deploy/DEPLOY.md` | 本文件 |

---

## 1. 前置条件与假设

| 项目 | 假设 / 要求 |
| --- | --- |
| 系统 | Ubuntu 22.04 / 24.04，或 Debian 12（x86_64） |
| 权限 | 有 `root`，或有 `sudo` 的普通用户 |
| 已有软件 | `git 2.43.0`（用来拉代码；没有也能用 `scp`/`tar` 传） |
| 没有的软件 | Java、Node、Maven、Docker —— 前三样**不需要装**（编译在镜像构建阶段完成），Docker 见 §2 |
| 磁盘 | 建议 ≥ 20 GB 空闲（镜像约 1.5 GB + MySQL 数据 + 站点产物） |
| 网络 | 需要能出网：`get.docker.com`（装 Docker）、Docker Hub（拉基础镜像）、Maven 中央仓库 / npm registry（构建期拉依赖） |
| 端口 | 只需要对外的 **80/tcp**。`8080`（后端）与 `3306`（MySQL）**不映射到宿主机** |

> **为什么 8080 / 3306 不对外**：浏览器只和 Nginx 说话（同一个源），后端 session/cookie、
> `/api/` 与 `/s/` 都由 Nginx 转发或直接出文件。数据库没有任何理由暴露在公网。

先确认几件事：

```bash
# 系统版本与架构
lsb_release -a 2>/dev/null || cat /etc/os-release
uname -m                       # 期望 x86_64

# 磁盘与内存
df -h /; free -h              # 期望内存 ~4Gi、根分区剩余 ≥ 20G

# 80 端口是否已经被占用（有输出就要处理，见 §9.1）
ss -ltnp 2>/dev/null | grep ':80 ' || echo "80 端口空闲"
```

---

## 2. 安装 Docker（目标机没有 Docker，必须先装）

**一条命令**（官方脚本，会自动装 `docker-ce` + `containerd` + `docker compose` 插件；
`--mirror Aliyun` 表示用阿里云的 apt 源下载安装包，国内会快很多）：

```bash
curl -fsSL https://get.docker.com | sudo sh -s -- --mirror Aliyun
sudo systemctl enable --now docker
sudo usermod -aG docker "$USER"      # 之后敲命令不用每条都加 sudo（重新登录后生效）
```

**验证**（三条都要成功）：

```bash
docker --version                  # Docker version 2x.x.x
docker compose version            # Docker Compose version v2.x.x  ← 注意是带横杠的 compose 子命令
sudo docker run --rm hello-world  # 打印 "Hello from Docker!"
```

> 如果 `get.docker.com` 打不开，用官方 apt 源手动装：
> <https://docs.docker.com/engine/install/ubuntu/>（照做同样能装上 `docker compose` 插件）。

**拉镜像慢 / 拉不下来**（国内常见）：给 Docker 配镜像加速，用**你自己的云厂商**提供的加速地址
（华为云 SWR、阿里云 ACR 控制台里都有，别抄网上早已失效的公共地址）：

```bash
sudo mkdir -p /etc/docker
sudo tee /etc/docker/daemon.json >/dev/null <<'EOF'
{ "registry-mirrors": ["https://<你的加速地址>"] }
EOF
sudo systemctl restart docker
```

装完 Docker 之后**重新登录一次 SSH**（让 `docker` 组的权限生效），再继续。

---

## 3. 把代码放到服务器上

仓库目前**没有配置 git 远端**（`git remote -v` 是空的），所以最稳的路子是**打包上传**；
如果你另有远端仓库，见 3.2。

### 3.1 打包上传（推荐）

在**你自己的机器**（本机的仓库根目录，Windows PowerShell 也行）执行：

```powershell
# 只传源码和部署文件：排除本地构建产物、依赖、数据目录、git 历史
tar --exclude=node_modules --exclude=target --exclude=.git --exclude=loom-data `
    --exclude=.m2repo --exclude=.nginx --exclude='*.log' `
    --exclude=.idea --exclude=.env --exclude=frontend/dist `
    -czf loom-src.tar.gz .

scp loom-src.tar.gz root@8.138.163.168:/opt/
```

然后在**服务器**上：

```bash
mkdir -p /opt/loom
tar -xzf /opt/loom-src.tar.gz -C /opt/loom
cd /opt/loom
ls          # 应该能看到 Dockerfile、docker-compose.yml、.env.example、deploy/、frontend/、loom-*/ …
```

> 用 Linux/macOS 传也可以：`tar --exclude=node_modules --exclude=target --exclude=.git -czf loom-src.tar.gz .`
> （或者 `rsync -av --exclude node_modules --exclude target --exclude .git ./ root@8.138.163.168:/opt/loom/`）

### 3.2 用 git clone（前提是远端已有本套部署文件）

```bash
git clone <仓库地址> /opt/loom
cd /opt/loom
ls Dockerfile docker-compose.yml .env.example deploy/nginx/nginx.docker.conf   # 必须都在
```

> 想保留 `git pull` 升级能力就得用这种方式；如果只是打包上传，升级只能重新传一遍（见 §8.4）。
>
> ⚠️ **`.env.example` 被仓库根的 `.gitignore` 忽略**（第 12 行 `.env.*`）。用 `git clone`
> 部署前先确认远端仓库里**真的有**这个文件；没有的话，提交时用
> `git add -f .env.example`，或者单独 `scp .env.example root@8.138.163.168:/opt/loom/`，
> 也可以干脆改用 §3.1 的打包方式（`tar` 会把被 git 忽略的文件一起打进去）。

---

## 4. 配置 `.env`（**两处必须改**）

```bash
cd /opt/loom
cp .env.example .env
openssl rand -base64 24      # 复制出来当 MySQL 密码
openssl rand -base64 18      # 复制出来当管理员密码
openssl rand -base64 32      # 想要固定主密钥的话，用这个（44 字符）
nano .env                    # 或 vim .env
```

改完之后**至少**是这样（`#` 后面是说明，真正的文件里可以保留注释）：

```dotenv
MYSQL_ROOT_PASSWORD=Xh8k...（刚才生成的 24 位）
MYSQL_DATABASE=loom
LOOM_SECRET_KEY=
LOOM_DEMO_SEED=true
LOOM_DEMO_EMAIL=lin@loom.local
LOOM_DEMO_PASSWORD=Qz3v...（刚才生成的 18 位，10 位以上！）
TZ=Asia/Shanghai
```

要点：

- **`MYSQL_ROOT_PASSWORD` / `LOOM_DEMO_PASSWORD` 留空会直接启动失败**
  （`docker-compose.yml` 里用了 `${VAR:?...}` 强制检查）。这是故意的。
- `LOOM_DEMO_PASSWORD` 要 **10 位以上**：平台自己的「修改密码 / 重置密码」规则就是 10–100 位，
  填个短密码会让你登录之后连改都改不动。
- `LOOM_SECRET_KEY`（API Key 加密主密钥）**留空也行**：首次启动会自动生成到数据卷里的
  `/data/.secret-key`，跟着卷一起被备份。但**一旦卷被删/换掉，库里所有 API Key 就解不开了**。
  想更保险就填一个固定的 44 字符 Base64（`openssl rand -base64 32`），并把它和数据库备份**分开保管**。
- `LOOM_DEMO_SEED=true` 只在**第一次启动、用户表为空**时创建这个管理员。
  登录成功后建议改成 `false`（见 §6.3）。

检查一下有没有漏改：

```bash
awk -F= '/^(MYSQL_ROOT_PASSWORD|LOOM_DEMO_PASSWORD)=/ { print $1, (length($2) > 0 ? "已填" : "!!! 还是空的 !!!") }' .env
```

---

## 5. 启动

```bash
cd /opt/loom
docker compose up -d --build
```

**首次构建要多久**：没有在目标机上实测过（见 §10 的说明），但按依赖量估算：

| 阶段 | 2 核 / 国内网络 | 说明 |
| --- | --- | --- |
| 拉基础镜像（maven / temurin / mysql / node / nginx） | 1–3 分钟 | 取决于网络与镜像加速 |
| 后端 `mvn package`（含依赖下载） | 3–8 分钟 | 2 核机器编译 + 从中央仓库拉几百个 jar |
| 前端 `npm ci && npm run build` | 1–3 分钟 | 含 `vue-tsc` 类型检查 |
| **合计** | **约 6–15 分钟**（首次） | 之后再改代码重建，靠层缓存通常 1–3 分钟 |

> 机器是 2 核，构建期会把 CPU 打满，这期间别在上面跑别的重活。
> 也可以在本机构建好镜像再传上去（见 §10.4），服务器上就只剩 `docker load`。

**看进度 / 看日志**：

```bash
docker compose ps                        # 三个服务，STATUS 里出现 (healthy) 才算好
docker compose logs -f --tail=100 loom   # 后端启动日志（Ctrl+C 退出，不影响容器）
docker compose logs -f --tail=100 mysql  # 数据库初始化日志
docker compose logs -f --tail=100 nginx  # Nginx
```

启动顺序由 `depends_on: condition: service_healthy` 保证：
`mysql` 健康 → `loom` 启动（跑 `schema.sql` 建表 + 建演示管理员）→ 健康后 → `nginx` 起来。
后端 `start-period` 是 90 秒，第一次启动时 `docker compose ps` 显示 `(health: starting)` 是正常的。

等到 **三个服务都是 `(healthy)`**：

```
NAME           IMAGE               STATUS
loom-mysql     mysql:8.0           Up (healthy)
loom-backend   loom-backend:latest Up (healthy)
loom-nginx     loom-web:latest     Up (healthy)
```

---

## 6. 首次登录

### 6.1 打开站点

浏览器访问：**<http://8.138.163.168/>**

用 `.env` 里的 `LOOM_DEMO_EMAIL` / `LOOM_DEMO_PASSWORD` 登录。
（登录页**不会**把演示账号印在界面上 —— 那组凭据只有 `.env` 里有。）

### 6.2 注册默认是关闭的 —— 加用户走管理台

`app_settings.registration.enabled` 默认是 `false`，所以登录页**没有「注册」入口**，
显示的是一行「自助注册已关闭，需要账号请联系管理员」。

加人：**登录 → 管理台 → 用户 → 「+ 新建用户」**（邮箱 + 昵称 + 密码，密码 10–100 位，
建完密码不再回显，线下交给本人，让他在「设置 → 修改密码」里改掉）。
忘了密码的走 **管理台 → 用户 → 「重置密码」**（会立刻吊销那个人的所有会话）。

### 6.3 登录后必须先做两件事

1. **给平台模型填 API Key**（不填的话，AI 建站会明确报 `60001 KEY_NOT_CONFIGURED`，不会假装成功）：
   **管理台 → 模型 → 选一个模型（如 `deepseek-flash`）→ 编辑 → 「API Key（只写，不回显）」→ 保存**。
   列表里那一行会变成 `Key 已配置`。
   > 容器需要能出网访问 `https://api.deepseek.com`。Key 在库里是密文
   > （`models.api_key_cipher`），加密用的主密钥就是 `.env` 里的 `LOOM_SECRET_KEY`
   > 或数据卷里的 `/data/.secret-key` —— **别丢**。
2. 把 `.env` 里的 `LOOM_DEMO_SEED` 改成 `false`，然后 `docker compose up -d loom`
   重建后端（`restart` 不会重新读 `.env`，见 §9.9）。
   它只影响"首次启动是否建演示账号"，已经建好的账号不会被删 —— 那个账号现在就是你的管理员，
   请在「设置 → 修改密码」里换成自己的强密码。

### 6.4 引擎：只能用 `api-direct`，两个 harness 引擎显示「未安装」

这台服务器 / 这个镜像里**没有 `claude`、也没有 `dsh`**，所以：

- 管理台 → 引擎里，`dsh`、`claude-code`（`kind='cli'`）会显示灰色的 **「未安装」** 标签；
- 工作台里选中这类引擎时，发送按钮是**禁用**的，并提示「这个引擎的 harness 没装在这台服务器上」；
- 就算绕过界面直接调接口，后端也会拒绝并返回 **`40012 HARNESS_NOT_INSTALLED`**
  （`AgentAdapterRegistry` 明确"绝不回退成直接调模型" —— 那会把"没装"伪装成"跑成功"）。

**生产环境默认用 `api-direct`（`kind='llm'`）：** 平台自己拼提示词、直接调模型 HTTP API，
不需要在服务器上装任何 harness。它只需要 §6.3 里那把 Key。

想真用 harness（`claude` / `dsh`）怎么办？见 §10.5。

### 6.5 走一遍主流程（5 分钟自检）

1. 新建站点 → 选 `api-direct` 引擎 → 给一句提示词 → 等它流式输出并生成文件；
2. 站点里「发布」→ 得到形如 `/s/<slug>/` 的地址；
3. 浏览器打开 <http://8.138.163.168/s/<slug>/> —— 应该能直接看到站点；
4. 管理台 → 站点/发布里能看到这条发布记录；站点详情里的「访问量」会在刷新后 +1
   （统计是 Nginx 用 `mirror` 异步镜像给后端的，见 `deploy/nginx/nginx.docker.conf` 注释）。

---

## 7. 验证清单

在服务器上逐条跑，每条后面的 `#` 注释是**期望结果**：

```bash
cd /opt/loom

# ① 三个容器都健康
docker compose ps                     # 三个 (healthy)

# ② 免登录配置接口（Nginx → 后端，验证反代通）
curl -s http://127.0.0.1/api/public/config
# 期望：{"code":0,"message":"ok","data":{"registrationEnabled":false}}

# ③ 公开元数据 / 演示账号
curl -s http://127.0.0.1/api/public/meta | head -c 200; echo
curl -s http://127.0.0.1/api/public/demo
# 期望：data 里是 .env 里那个邮箱（不是密码）

# ④ 首页（前端 dist 由 Nginx 托管）
curl -s -o /dev/null -w '%{http_code} %{content_type}\n' http://127.0.0.1/
# 期望：200 text/html

# ⑤ 还没发布过站点时，/s/ 应该是 404（发布后换成你的 slug 会变成 200）
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1/s/nothing-here/
# 期望：404

# ⑥ 隐藏文件一律 403（前端、站点产物两条路径都试）
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1/.env
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1/s/x/.git/config
# 期望：两个都是 403

# ⑦ 数据目录结构（.secret-key / .lock / workspaces / deploy 都在卷里）
docker compose exec loom ls -la /data

# ⑧ 后端能写 MySQL（能看到表）
docker compose exec mysql sh -c 'mysql --user=root --password="$MYSQL_ROOT_PASSWORD" -e "SHOW TABLES" loom'

# ⑨ 端口暴露面：只有 80
ss -ltnp | grep -E ':(80|8080|3306)\s' || true
# 期望：只看得到 80（docker-proxy），没有 8080、没有 3306

# ⑩ 2 核 4G 的调优参数真的进去了
docker compose exec loom env | grep -E 'LOOM_DATA_DIR|HIKARI|JAVA_OPTS'
# 期望：LOOM_DATA_DIR=/data、HIKARI…MAXIMUM_POOL_SIZE=5、JAVA_OPTS 里有 -Xmx768m
```

浏览器最后确认一次：**<http://8.138.163.168/>** 能打开登录页，登录后能进工作台。

---

## 8. 常用运维

### 8.1 看日志

```bash
docker compose logs -f --tail=200 loom            # 后端（业务日志都在这儿）
docker compose logs -f --tail=200 nginx           # 访问日志 / 上游错误
docker compose logs --tail=200 mysql              # 数据库
docker compose exec nginx nginx -T | less         # 看 Nginx 实际生效的完整配置
```

后端日志里这几行代表启动成功：

```
[store] 已锁定数据目录 /data
[user] 使用 /data/.secret-key 作为 API Key 加密主密钥      （或：使用 LOOM_SECRET_KEY …）
Tomcat started on port 8080
```

### 8.2 重启 / 停止 / 重建

```bash
docker compose restart loom          # 只重启后端（不会重读 .env！见 §9.9）
docker compose up -d loom            # 重建后端容器（改了 .env / compose 之后用这个）
docker compose restart nginx         # 改了 nginx.docker.conf 之后（挂载是 ro 卷，改完即生效）
docker compose stop                  # 全停（数据保留）
docker compose up -d                 # 全起
docker compose down                  # 删容器和网络（**卷保留**）
```

> ⚠️ **`docker compose down -v` 会连数据卷一起删掉** —— MySQL 数据、站点源码、
> `/data/.secret-key` 全部没了，且 `.secret-key` 没了之后库里的 API Key 再也解不开。别手滑。

### 8.3 备份（数据库 + 数据卷 + .env）

```bash
cd /opt/loom
mkdir -p /var/backups/loom
STAMP=$(date +%F-%H%M)

# ① MySQL 全量导出（在容器里执行，密码走容器内的环境变量，不出现在宿主机命令行/历史里）
docker compose exec -T mysql sh -c \
  'exec mysqldump --user=root --password="$MYSQL_ROOT_PASSWORD" \
   --single-transaction --routines --triggers --default-character-set=utf8mb4 loom' \
  | gzip > /var/backups/loom/db-$STAMP.sql.gz

# ② 数据卷（.secret-key / .lock / workspaces / deploy 全在这里）
docker run --rm -v loom-data:/data:ro -v /var/backups/loom:/backup alpine \
  tar czf /backup/loom-data-$STAMP.tar.gz -C /data .

# ③ .env（里面有主密钥和两个密码）
cp .env /var/backups/loom/env-$STAMP.bak

ls -lh /var/backups/loom | tail -3
```

放进 crontab（每天 03:10）：

```bash
sudo tee /opt/loom/backup.sh >/dev/null <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
cd /opt/loom
mkdir -p /var/backups/loom
STAMP=$(date +%F-%H%M)
docker compose exec -T mysql sh -c 'exec mysqldump --user=root --password="$MYSQL_ROOT_PASSWORD" --single-transaction --routines --triggers --default-character-set=utf8mb4 loom' | gzip > /var/backups/loom/db-$STAMP.sql.gz
docker run --rm -v loom-data:/data:ro -v /var/backups/loom:/backup alpine tar czf /backup/loom-data-$STAMP.tar.gz -C /data .
cp .env /var/backups/loom/env-$STAMP.bak
find /var/backups/loom -type f -mtime +14 -delete
EOF
sudo chmod +x /opt/loom/backup.sh
( crontab -l 2>/dev/null; echo "10 3 * * * /opt/loom/backup.sh" ) | crontab -
```

**恢复**（务必先 `down`，别在跑着的时候覆盖）：

```bash
cd /opt/loom
docker compose down
# 卷
docker run --rm -v loom-data:/data -v /var/backups/loom:/backup alpine \
  sh -c 'rm -rf /data/* /data/.[!.]* 2>/dev/null; tar xzf /backup/loom-data-<时间>.tar.gz -C /data'
docker compose up -d mysql            # 先只起数据库
gunzip -c /var/backups/loom/db-<时间>.sql.gz | \
  docker compose exec -T mysql sh -c 'exec mysql --user=root --password="$MYSQL_ROOT_PASSWORD" loom'
docker compose up -d                  # 再起后端和 Nginx
```

> **`.secret-key` 和数据库必须成对备份**：只恢复数据库而不恢复 `/data/.secret-key`，
> 所有 `api_key_cipher` 都是废密文（症状见 §9.4）。

### 8.4 升级

```bash
cd /opt/loom

# 方式 A：用 git 部署的
git pull
docker compose up -d --build

# 方式 B：打包上传的 —— 重新传一份覆盖（保留 .env）
#   本机：tar -czf loom-src.tar.gz . && scp loom-src.tar.gz root@8.138.163.168:/opt/
#   服务器：
cd /opt/loom && tar -xzf /opt/loom-src.tar.gz -C /opt/loom
docker compose up -d --build

# 升级后确认
docker compose ps
docker compose logs --tail=50 loom
```

- 数据都在卷里（`loom-data`、`loom-mysql-data`），`--build` **不会**动它们。
- 表结构：后端启动时会跑 `schema.sql`，里面全是 `CREATE TABLE IF NOT EXISTS`，可重复执行。
  但如果新版本给旧表**加列**，这里不会自动迁移 —— 升级前**先备份**（§8.3），遇到报错看 §9。
- 回滚：把代码切回上一个版本再 `up -d --build`（数据库是否要回滚取决于那次变更，所以升级前备份）。

---

## 9. 故障排查

### 9.1 `docker compose up` 报 80 端口被占用

```bash
sudo ss -ltnp | grep ':80 '
```

- 占用者是宿主机的 nginx/apache：`sudo systemctl disable --now nginx`（或用 `apache2`）。
- 或者换个端口：改 `docker-compose.yml` 里 nginx 的 `ports: - "8080:80"`，然后
  `docker compose up -d nginx`，访问 **http://8.138.163.168:8080/**。

### 9.2 后端反复重启 / 连不上 MySQL

```bash
docker compose ps                     # 看 mysql 是不是 healthy
docker compose logs --tail=100 mysql
docker compose logs --tail=100 loom
```

- 日志里 `Access denied for user 'root'`：后端是从**另一个容器**连过来的，
  `docker-compose.yml` 已经设了 `MYSQL_ROOT_HOST: "%"`；如果改过它，请检查。
- 日志里 `Communications link failure` / `Connection refused`：MySQL 还没起来。
  首次初始化在 2 核机器上要几十秒，等 `(healthy)` 再看。
- 只有 Nginx 起不来，日志是 `host not found in upstream "loom"`：Nginx 在**启动时**就要解析
  `proxy_pass http://loom:8080` 里的服务名，解析不到就不启动。通常是后端容器没起、
  被单独 `docker run` 改名了，或者你只 `docker compose up -d nginx` 而跳过了 loom。
  先把后端拉起来（`docker compose up -d loom`，等 `(healthy)`），再 `up -d nginx`。
- **改了 `MYSQL_ROOT_PASSWORD` 之后连不上**：这个变量**只在数据库卷第一次初始化时生效**。
  旧卷里的密码还是旧的。用**旧密码**进去改成新密码（数据保留，别急着删卷）：

  ```bash
  # <旧密码> = 上一次 .env 里用的那个；<新密码> = 现在 .env 里的
  docker compose exec -T -e MYSQL_PWD='<旧密码>' mysql mysql --user=root <<'SQL'
  ALTER USER 'root'@'%'         IDENTIFIED BY '<新密码>';
  ALTER USER 'root'@'localhost' IDENTIFIED BY '<新密码>';
  FLUSH PRIVILEGES;
  SQL
  docker compose up -d loom        # 后端重连
  ```

  旧密码也忘了的话，只能删卷重来（**会丢全部数据**，先想清楚）：
  `docker compose down && docker volume rm loom-mysql-data`。

### 9.3 `StoreLock` 拿不到（后端启动失败）

日志关键词：

```
另一个 Loom 实例正在使用该数据目录，请先停止它: /data
数据目录已被本进程内的另一个实例占用: /data
```

`StoreLock` 是**单实例文件锁**（锁的是 `/data/.lock`），所以：

```bash
docker compose ps -a                      # 是不是有两个 loom 容器（旧的没删？）
docker ps -a | grep loom-backend
```

- 有两个就 `docker compose down` 然后 `docker compose up -d`；
- **别用** `--scale loom=2`，也**别**在 compose 里写 `deploy.replicas` —— 第二个副本必失败（这是设计如此）；
- NFS/网络盘上文件锁不可靠，数据目录必须是本地卷（本套件用的命名卷就是本地的）。
- 如果日志换成了 `无法创建数据目录或锁文件: /data` / `写入主密钥文件失败`：**卷的属主不对**
  （比如早先用 root 跑过）。后端以 uid 1001 运行，把属主改回来再起：
  ```bash
  docker compose down
  docker run --rm -v loom-data:/data alpine chown -R 1001:1001 /data
  docker compose up -d
  ```

### 9.4 API Key 全部解不开（`.secret-key` 丢了 / 换了）

症状：调用模型报 `API Key 解密失败，请重新添加`（`KEY_DECRYPT_FAILED`），管理台里 Key 还显示「已配置」。

原因：`models.api_key_cipher` 是用主密钥加密的，主密钥来自
`.env` 的 `LOOM_SECRET_KEY` **或** `/data/.secret-key`。主密钥变了，旧密文就全废。

处理：
1. 从备份里把 `/data/.secret-key` 找回来（§8.3 的 `loom-data-*.tar.gz` 里就有）；
2. 或者如果当初在 `.env` 里填过 `LOOM_SECRET_KEY`，把它恢复回去（注意：**填了环境变量就优先用环境变量**，
   两者不一致时以环境变量为准）；
3. 实在找不回来：只能让管理员在「管理台 → 模型」里把每个模型的 Key **重新填一遍**。
   （站点内容、用户、会话都在 MySQL 里，不受影响。）

### 9.5 内存不够 / 容器被 OOM 杀掉

```bash
free -h
docker stats --no-stream
dmesg -T | grep -i -E 'out of memory|killed process' | tail
```

- 本套件的参数已按 4G 调好：JVM `-Xmx768m`、MySQL `innodb_buffer_pool_size=128M`、hikari 5。
- 先加 swap（最省事，2G 就够这个量级）：
  ```bash
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
  ```
- 还要再省，就把 `docker-compose.yml` 里 `loom` 的 `JAVA_OPTS` 显式写成 `-Xmx640m ...` 再 `up -d loom`。
- 确认没有误开多副本（§9.3）。

### 9.6 页面能打开，但 AI 输出「卡住」不流式（SSE）

`/api/` 是 SSE 长连接，任何一层缓冲都会让它"攒着不发"：

```bash
# ① 确认容器里的配置真的关掉了缓冲（应该看到 proxy_buffering off）
docker compose exec nginx nginx -T | grep -A12 'location /api/'

# ② 直连后端验证（在容器里，绕过 Nginx）
docker compose exec loom curl -s -N -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/api/public/config

# ③ 看 Nginx 错误日志有没有 upstream timeout
docker compose logs --tail=100 nginx
```

- 本套件的 `nginx.docker.conf` 里 `proxy_buffering off` + `proxy_read_timeout 1800s` 都已配好；
- 如果前面还挂了**云厂商的 SLB / CDN / WAF**，要在那一层也关掉响应缓冲、把超时调到 ≥ 30 分钟；
- 浏览器 F12 → Network 看那条 `/api/...` 请求是否 `pending` 且逐步出现数据。

### 9.7 `413 Request Entity Too Large`

`/api/` 里已经设了 `client_max_body_size 32m`。如果还报 413，说明前面还有一层代理
（例如云厂商 SLB）限制更小，去那一层上调；真实的站点大小上限由后端
`app_settings` 的 `max-site-size-mb` / `max-site-files` 决定。

### 9.8 `/s/<slug>/` 返回 403 或 404

```bash
docker compose exec loom  ls -la /data/deploy/s | head
docker compose exec nginx ls -la /data/deploy/s | head    # 只读挂载，两边应该一样
docker compose logs --tail=50 loom | grep '\[deploy\]'
```

- **404**：这个 slug 没有发布产物（没发布 / 已撤除）。后端日志里有
  `[deploy] 站点 xxx 已发布到 /s/<slug>/` 才是真的发布成功。
- **403**：`nginx` 进程（容器里的 `nginx` 用户，uid 101）读不到文件 —— 通常是权限问题：
  文件属主是 `loom`(1001) 且权限掉了（`600`）；或者请求命中了隐藏文件规则
  （路径里有以 `.` 开头的段，例如 `.staging`、`.git`，这是**故意**的）。
  修：
  ```bash
  docker compose exec loom sh -c 'chmod -R o+rX /data/deploy && find /data/deploy -type d -exec chmod o+x {} +'
  ```
- 发布是"整目录原子换名"（`/data/deploy/.staging/<slug>` → `/data/deploy/s/<slug>`），
  所以发布过程中不会出现"半个站点"。

### 9.9 改了 `.env` 但不生效

`environment:` 是**容器创建时**注入的，`docker compose restart` 不会重读 `.env`。必须**重建容器**：

```bash
docker compose up -d loom        # 会检测到配置变化并重建
docker compose exec loom env | grep LOOM_    # 确认新值已经进去了
```

同理，改了 `docker-compose.yml` 也要 `up -d`（不是 `restart`）。

### 9.10 构建失败（拉依赖超时 / 编译报错）

```bash
docker compose build loom      # 单独构建后端，错误会直接打出来
docker compose build nginx
```

- `Could not transfer artifact ...` / `ETIMEDOUT`：构建机连不上 Maven 中央仓库 / npm registry。
  挂上构建机可用的代理，或按 `Dockerfile` 里注释的提示换成国内镜像源；重试即可（层缓存会接着上次）。
- `npm ci` 报 `EUSAGE`：`package-lock.json` 与 `package.json` 不同步 —— 两个 Dockerfile 都写了
  `|| npm install` 兜底，会自己算一次依赖树。
- `out of memory` 出现在 maven 阶段：2 核机器同时编译前后端容易吃紧，先 `docker compose build loom`，
  再 `docker compose build nginx`，分开建。

### 9.11 引擎显示「未安装」，建站做不了

见 §6.4 —— 这是**预期行为**（容器里没有 `claude`/`dsh`）。改用 `api-direct` 引擎，
并确认 §6.3 的 Key 已配置。想在容器里跑真 harness 见 §10.5。

---

## 10. 资源说明（2 核 4G）

### 10.1 内存参数怎么定的

| 位置 | 参数 | 为什么是这个值 |
| --- | --- | --- |
| 后端 | `-Xmx768m` / `-Xms384m` | MySQL 还要占几百 MB，给系统和页缓存留出余量 |
| 后端 | `-XX:MaxMetaspaceSize=192m` | 封顶，避免类加载把内存吃穿 |
| 后端 | `-XX:+UseSerialGC` | 2 核小机器：SerialGC 没有 G1 的 region/记忆集开销，内存与 CPU 都更省；768M 堆的停顿是几十毫秒级，对短请求 + SSE 够用。堆若要上 2G 才考虑换回 G1 |
| 后端 | hikari `maximum-pool-size: 5` | 用 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: "5"` 覆盖 `application.yml` 里的 10（不改源码，见 §10.6） |
| MySQL | `innodb_buffer_pool_size=128M` | 这个量级的数据量够用，再大就是和后端抢内存 |
| MySQL | `max_connections=50`（默认 151） | 每连接都要内存；后端只开 5 条 |
| MySQL | `performance_schema=OFF` / `mysqlx=OFF` | 省几十 MB，且少一个监听端口 |
| Nginx | 无特殊参数 | worker 跟随 2 核 |

> **hikari 连接池 5 条是怎么生效的**：`loom-boot/src/main/resources/application.yml` 里写死的是
> `maximum-pool-size: 10`，本套件**没有改后端源码/yml**，而是在 `docker-compose.yml` 的
> `loom.environment` 里加了一行 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: "5"`。
> Spring Boot 的宽松绑定会把它绑到 `spring.datasource.hikari.maximum-pool-size`（环境变量优先级高于 yml）。
> 验证：`docker compose exec loom env | grep HIKARI`，以及启动日志里 hikari 的 `maximumPoolSize=5`。

### 10.2 占用表（**估算值，不是实测**）

> 诚实说明：本套件是在一台**没有 Docker** 的开发机上做的，下面这张表是**按参数推算**的典型值，
> **不是**在 8.138.163.168 上实测出来的。装好之后请用 §10.3 的命令量一遍，把真数字填进来。

| 服务 | 常驻 RSS（估算） | 说明 |
| --- | --- | --- |
| `mysql` | 350–600 MB | 128M buffer pool + 连接/线程/元数据；compose 限制 1g |
| `loom`（JVM） | 1.1–1.4 GB | Xmx768 + Metaspace≤192 + 线程栈/CodeCache；compose 限制 1.5g |
| `nginx` | 10–30 MB | 静态文件 + 反代；compose 限制 128m |
| 系统 / page cache / Docker daemon | 剩余 | 4G 里还剩 1.5 GB 以上，属于健康区间 |
| **合计** | **约 1.6–2.1 GB** | 2 核在"一个用户建站"的场景下 CPU 不会成为瓶颈；构建期除外 |

### 10.3 怎么量真实占用

```bash
docker stats --no-stream                       # 三个容器的 CPU / MEM 实时快照
free -h                                        # 宿主机整体
docker compose exec loom sh -c 'cat /sys/fs/cgroup/memory.current 2>/dev/null'   # 后端 cgroup 用量（字节）
```

### 10.4 不想在服务器上构建？在本机构建再传（可选）

```bash
# 本机（架构必须和服务器一致：x86_64）
docker compose build
docker save loom-backend:latest loom-web:latest | gzip > loom-images.tar.gz
scp loom-images.tar.gz root@8.138.163.168:/opt/

# 服务器
gunzip -c /opt/loom-images.tar.gz | docker load
cd /opt/loom && docker compose up -d          # 注意：不要带 --build
```

### 10.5 想用真 harness（`claude` / `dsh`）怎么办

现状：**镜像里没有 `claude`/`dsh`**（它们是 `kind='cli'` 的引擎，需要本机有对应的可执行文件），
所以生产环境默认只能用 **`api-direct`**。三条路，按省事程度排：

1. **（推荐）继续用 `api-direct`**：零额外依赖，能覆盖"AI 建站"的主流程。
2. **把 harness 装进 `loom` 镜像**：在 `Dockerfile` 的 runtime 阶段追加（示意，**本套件未包含**）：
   ```dockerfile
   RUN apt-get update && apt-get install -y --no-install-recommends nodejs npm \
    && rm -rf /var/lib/apt/lists/*
   RUN npm i -g @anthropic-ai/claude-code      # 或你用的 dsh CLI
   ```
   注意：① 体积会大几百 MB；② harness 以容器用户 `loom` 身份跑，工作目录是
   `/data/workspaces/<siteId>`，要能在那儿读写；③ 它自己也要出网、也要凭据
   （`ANTHROPIC_API_KEY` 之类），**别把凭据写进镜像**，用 `environment:` 注入；
   ④ 装完在「管理台 → 引擎」里确认那一行的「未安装」标签消失。
3. **不在容器里跑后端**：容器只跑 `mysql` + `nginx`，后端按开发方式跑在宿主机上
   （需要装 JDK 21 + Node，并让 `LOOM_DATA_DIR` 指向 `/opt/loom-data`）。
   这台机器现在没有 Java，要额外装一套运行时，维护成本最高，只在必须用 harness 时才考虑。

> 无论哪条路，**`/s/` 站点产物必须仍然落在 `loom` 后端能写、`nginx` 能只读访问的那个目录**
> （本套件里是命名卷 `loom-data` 的 `/data/deploy`）。

### 10.6 一处"没改源码"的覆盖（提前说清）

`loom-boot/src/main/resources/application.yml` 里 hikari 的 `maximum-pool-size` 写死是 **10**。
本套件按 2 核 4G 的要求压到 **5**，但**没有改后端源码或 yml**，而是靠环境变量覆盖：

```yaml
# docker-compose.yml → services.loom.environment
SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: "5"
```

Spring Boot 的宽松绑定会把它映射到 `spring.datasource.hikari.maximum-pool-size`，
环境变量优先级高于 yml。验证方式：

```bash
docker compose exec loom env | grep HIKARI
docker compose up -d loom && docker compose logs --tail=50 loom | grep -i hikari
```

同理，以后想临时调参数（超时、日志级别）都可以走这条路，不必重建镜像 —— 但记住
`environment:` 只在容器创建时注入，改完要 `docker compose up -d loom`（不是 `restart`）。

---

## 附录 A：路径对照表

| 宿主机 / 卷 | 容器内 | 谁用 | 内容 |
| --- | --- | --- | --- |
| 命名卷 `loom-data` | `/data`（`loom`，读写） | 后端 | `.lock`、`.secret-key`、`workspaces/{siteId}/`、`deploy/s/{slug}/`、`deploy/.staging/` |
| 命名卷 `loom-data` | `/data`（`nginx`，**只读**） | Nginx | 只读 `/data/deploy/s/{slug}/`（HTTP 路径 `/s/{slug}/…`） |
| 命名卷 `loom-mysql-data` | `/var/lib/mysql` | MySQL | 数据库文件 |
| `./deploy/nginx/nginx.docker.conf` | `/etc/nginx/nginx.conf`（只读） | Nginx | 容器版配置（改完 `restart nginx` 即生效） |
| 镜像内 `/app/loom.jar` | 同左 | 后端 | Spring Boot fat jar（构建产物） |
| 镜像内 `/usr/share/nginx/html/` | 同左 | Nginx | 前端 `dist`（构建产物） |

URL → 磁盘的完整链条（已对着代码核过）：

```
GET /s/real-ai/index.html
  → nginx: location /s/ { root /data/deploy; }
  → 磁盘  /data/deploy/s/real-ai/index.html
  → 也就是后端 WorkspaceStore.deployRoot() = {LOOM_DATA_DIR}/deploy/s
        + Deployment.entryPath = "s/<slug>/index.html"
```

## 附录 B：安全加固（可选，但建议）

1. **换掉 root 连库**：
   ```bash
   docker compose exec mysql sh -c 'mysql --user=root --password="$MYSQL_ROOT_PASSWORD" loom' <<'SQL'
   CREATE USER 'loom'@'%' IDENTIFIED BY '<一个强密码>';
   GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, REFERENCES ON loom.* TO 'loom'@'%';
   FLUSH PRIVILEGES;
   SQL
   ```
   然后把 `docker-compose.yml` 里 `loom` 的 `LOOM_DB_USER: root` / `LOOM_DB_PASSWORD: ${MYSQL_ROOT_PASSWORD...}`
   改成 `loom` 与 `${LOOM_DB_PASSWORD:?...}`（并把值写进 `.env`），再 `docker compose up -d loom`。
   注意后端启动时会跑 `schema.sql`（`CREATE TABLE IF NOT EXISTS`），上面这组权限够用。
   **同时要把 `SPRING_DATASOURCE_URL` 里的 `&createDatabaseIfNotExist=true` 去掉** ——
   库已经由 `MYSQL_DATABASE` 建好了，而普通账号没有 `CREATE DATABASE` 权限，
   留着这个参数会在建立连接时报 `Access denied`（这条最容易踩）。
2. **别把 3306 / 8080 暴露出去**：本套件没映射，改端口时也别加。
3. **上 HTTPS**：两条常见路 —— ① 在云厂商 SLB 上终止 TLS，回源到这台机器的 80；
   ② 宿主机装 Caddy（或带 certbot 的 Nginx）终止 TLS，再反代到本套件 —— 后者要把 compose 的
   `ports` 改成 `"127.0.0.1:8080:80"`，别和宿主机抢 80。session cookie 是
   `same-site=lax`（`application.yml` 里定的），在 HTTPS 下同样工作。
4. **定期备份并异地保存**：§8.3 的三个产物（db / loom-data / .env）—— 少一个都可能"能起来但数据不全"。
5. **`.env` 权限**：`chmod 600 /opt/loom/.env`（里面有主密钥和两个密码）。
