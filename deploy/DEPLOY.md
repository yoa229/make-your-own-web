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
| `.env.example` | 环境变量模板（密码、主密钥、平台 Key、演示账号、时区） |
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
| 网络 | 需要能出网：`get.docker.com`（装 Docker）、Docker Hub（拉基础镜像 —— 国内**必须**配加速器，见 §2.1）、Maven 仓库 / npm registry（构建期拉依赖 —— 本套件已默认走阿里云 / npmmirror，见 §5.1） |
| 端口 | 只需要对外的 **80/tcp**。`8080`（后端）与 `3306`（MySQL）**不映射到宿主机** |

> **为什么 8080 / 3306 不对外**：浏览器只和 Nginx 说话（同一个源），后端 session/cookie、
> `/api/` 与 `/s/` 都由 Nginx 转发或直接出文件。数据库没有任何理由暴露在公网。

> 这张表说的是**服务器**：Node / Java / Maven 一个都不用装（镜像里全有）。但要在**开发机**上
> 直接跑 `kind='cli'` 的引擎（不进容器）时，本机还需要 Node ≥ 22 + 两个全局 CLI + Windows 的软链权限
> —— 见 **§10.5.9**。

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

### 2.1 配置镜像加速（国内必做）

`docker compose build` 的第一步要从 **Docker Hub** 拉 5 个基础镜像：

```
maven:3.9-eclipse-temurin-21     eclipse-temurin:21-jre     node:22-alpine
nginx:1.27-alpine                mysql:8.0
```

Docker Hub 在国内基本拉不动（卡在 `Retrying` / `i/o timeout`）。**这一节不配，后面一定卡死在这里**，
而且它**不在仓库的任何文件里** —— 是服务器上 Docker 守护进程的配置。配一次，永久生效。

写 `/etc/docker/daemon.json`（一次可以写多个地址，Docker 会**依次尝试**，第一个不通就试下一个）：

```bash
sudo mkdir -p /etc/docker
sudo cp /etc/docker/daemon.json /etc/docker/daemon.json.bak 2>/dev/null || true   # 已存在就先备份
sudo tee /etc/docker/daemon.json >/dev/null <<'EOF'
{
  "registry-mirrors": [
    "https://mirror.ccs.tencentyun.com",
    "https://<你自己的阿里云加速器地址>",
    "https://docker.m.daocloud.io"
  ]
}
EOF
sudo systemctl restart docker
sudo systemctl status docker --no-pager | head -5
```

上面三个地址分别是什么、怎么取舍：

| 候选 | 说明 |
| --- | --- |
| `https://mirror.ccs.tencentyun.com` | **腾讯云内网加速器**。这台机器（8.138.163.168）就在腾讯云上，同地域可用，走内网、不计流量，通常最快。**不适用**于阿里云/华为云/家宽机器（不解析、不通） |
| `https://<你的ID>.mirror.aliyuncs.com` | **阿里云个人加速器**。最稳，但地址是**按账号**生成的：登录阿里云 → 容器镜像服务 ACR → 镜像工具 → 镜像加速器，复制那里给你的地址（形如 `https://abcd1234.mirror.aliyuncs.com`）。**需要实名认证**，没有现成的公共地址可抄 |
| `https://docker.m.daocloud.io`（DaoCloud）<br>`https://docker.xuanyuan.me`（轩辕镜像）<br>`https://docker.1ms.run`（毫秒镜像） | **社区公共代理**。零门槛、立刻能用，但都是民间服务，**随时可能关停**，只当兜底。用之前最好先在浏览器里开一下确认还活着 |

> ⚠️ **别照抄网上的地址就完事，也别只配一个。** 加速器失效是常态（国内公共镜像站这两年成批关停）：
> - 表格第一行那个 `<你自己的阿里云加速器地址>` 是**占位符**，必须换成你在控制台拿到的、
>   属于自己账号的地址（**需要实名 / 控制台获取，不能凭空写**）；
> - 配了 3 个地址的好处就是"第一个死了还有第二个"；
> - 一个可用的都没配上时，Docker 会一直重试那个坏地址，比不配还慢。

**验证**（三条命令就是验收标准，`docker pull` 全绿再继续往下走）：

```bash
# ① 守护进程真的读到了配置（能列出你写的地址就对了）
docker info | grep -A5 'Registry Mirrors'

# ② 拉一个小/中等镜像试水（10 秒内开始下载才算通）
time docker pull mysql:8.0

# ③ 把构建要用的 5 个基础镜像一次性拉齐（先付清，后面 build 就不用重复拉）
docker pull maven:3.9-eclipse-temurin-21
docker pull eclipse-temurin:21-jre
docker pull node:22-alpine
docker pull nginx:1.27-alpine
```

- ① 输出里没有你写的地址 → `daemon.json` 写坏了：**JSON 不许有尾随逗号、不许写注释**，
  或者占位符 `<...>` 忘了替换（dockerd 解析不了这种 URL，会跳过它）。
  `sudo systemctl status docker` 会说明原因；改好再 `sudo systemctl restart docker`。
- ②③ 里某条一直重试 / 超时 → 换 **列表里的下一个** 地址，`systemctl restart docker` 再试；
  全都不行就照表格第 2 行去控制台拿自己的阿里云地址。
- 这些都记住：`docker compose build` 只会**复用**本地已有的基础镜像，不会重复拉，
  所以这一步花的时间是一次性的。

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
LOOM_PLATFORM_API_KEY=sk-...（平台免费额度用的 Key，见下）
LOOM_DEMO_SEED=true
LOOM_DEMO_EMAIL=lin@loom.local
LOOM_DEMO_PASSWORD=Qz3v...（刚才生成的 18 位，10 位以上！）
# ↓ 想让 claude-code / dsh 这两个"真 harness"引擎可用才需要这三行，否则留空即可
ANTHROPIC_BASE_URL=https://api.deepseek.com/anthropic
ANTHROPIC_AUTH_TOKEN=sk-...（和上面那把可以同一把）
ANTHROPIC_MODEL=deepseek-v4-flash
DEEPSEEK_API_KEY=sk-...（dsh 用的，同上，可同一把）
TZ=Asia/Shanghai
MAVEN_MIRROR=https://maven.aliyun.com/repository/public
NPM_REGISTRY=https://registry.npmmirror.com
```

要点：

- **`MYSQL_ROOT_PASSWORD` / `LOOM_DEMO_PASSWORD` 留空会直接启动失败**
  （`docker-compose.yml` 里用了 `${VAR:?...}` 强制检查）。这是故意的。
- `LOOM_DEMO_PASSWORD` 要 **10 位以上**：平台自己的「修改密码 / 重置密码」规则就是 10–100 位，
  填个短密码会让你登录之后连改都改不动。
- **`LOOM_PLATFORM_API_KEY` 决定「系统免费额度」能不能用，建议第一件事就填上**：
  启动时后端会把这把 Key 加密写进**所有还没配 Key 的平台模型**（`category='system'`），
  已经有 Key 的模型一个字节都不动。**填了它，新用户注册/开户后就能直接用那 50 万免费额度**
  ——不需要自建模型、也不需要在管理台逐个点；
  **不填就只能自建模型**：平台模型照旧显示，但用户选中就报 `60001 KEY_NOT_CONFIGURED`，
  而自建模型用的是用户自己的 Key、**不限额**，于是"系统免费额度"这件事一次都不会发生。
  没填时启动日志里会有一条 WARN 点名缺 Key 的模型；也可以登录后到「管理台 → 模型」逐个补。
- `LOOM_SECRET_KEY`（API Key 加密主密钥）**留空也行**：首次启动会自动生成到数据卷里的
  `/data/.secret-key`，跟着卷一起被备份。但**一旦卷被删/换掉，库里所有 API Key 就解不开了**。
  想更保险就填一个固定的 44 字符 Base64（`openssl rand -base64 32`），并把它和数据库备份**分开保管**。
- `LOOM_DEMO_SEED=true` 只在**第一次启动、用户表为空**时创建这个管理员。
  登录成功后建议改成 `false`（见 §6.3）。
- 最后两行 `MAVEN_MIRROR` / `NPM_REGISTRY` 是**构建期**的镜像源（只影响编译，不影响运行时容器）：
  **国内保持默认不用动**；哪天要在能直连官方源的机器上构建，把它们**留空**就回官方源。
  细节和验证命令见 §5.1。
- `ANTHROPIC_BASE_URL` / `ANTHROPIC_AUTH_TOKEN` / `ANTHROPIC_MODEL` / `DEEPSEEK_API_KEY`
  是**两个真 harness 引擎**（`claude-code`、`dsh`）的凭据，**和 `api-direct` 无关**：
  留空不影响建站主流程（`api-direct` 照常可用），只是那两个引擎跑不通。
  配法、验证、以及"为什么不填 `ANTHROPIC_MODEL` 就一定失败"见 **§10.5**。

检查一下有没有漏改：

```bash
awk -F= '/^(MYSQL_ROOT_PASSWORD|LOOM_DEMO_PASSWORD)=/ { print $1, (length($2) > 0 ? "已填" : "!!! 还是空的 !!!") }' .env
```

---

## 5. 启动

### 5.1 构建前先过一遍：国内网络的三个坑

`docker compose up -d --build` 要从**三个不同的地方**下载东西，任何一个慢/不通，构建都会卡住或超时失败：

| 环节 | 从哪拉 | 本套件的国内默认 | 出问题时改哪里 |
| --- | --- | --- | --- |
| ① 基础镜像（5 个） | Docker Hub | **没有默认，必须先配** | 服务器上的 `/etc/docker/daemon.json` → 见 §2.1。**不用改仓库里的任何文件** |
| ② Maven 依赖（几百个 jar） | Maven Central | 阿里云公共仓库（`Dockerfile` 的 `ARG MAVEN_MIRROR`） | `.env` 里的 `MAVEN_MIRROR` |
| ③ npm 依赖（`node_modules`） | registry.npmjs.org | npmmirror（`deploy/nginx/Dockerfile` 的 `ARG NPM_REGISTRY`） | `.env` 里的 `NPM_REGISTRY` |

#### 坑 1：基础镜像拉不动

**现象**：`docker compose build` 第一步就停住，日志里反复出现
`failed to do request: ... dial tcp ... i/o timeout`，或者 `docker pull mysql:8.0` 十分钟没动静。

**处理**：见 **§2.1** —— 服务器上配 `daemon.json` 的 `registry-mirrors`。
这里要说明一点：两个 Dockerfile 里的 `FROM maven:3.9-eclipse-temurin-21` 这类写法是**故意保持标准名字**的，
加速器改写的是实际拉取的地址，所以**镜像名不要改**（写成 `xxx.mirror.aliyuncs.com/library/mysql:8.0`
之类的反而会把"换源"这件事焊死在代码里，换一台机器就崩）。

**验证**（不跑构建，先确认镜像本身拉得到）：

```bash
docker pull mysql:8.0                                   # 通就行
docker run --rm maven:3.9-eclipse-temurin-21 mvn -v     # 期望：Apache Maven 3.9.x + Java 21
docker run --rm node:22-alpine node -v                  # 期望：v22.x
```

#### 坑 2：Maven 依赖慢（`Downloading from central` 卡住）

`Dockerfile` 里生成了 `/build/.m2-settings.xml`，`<mirrorOf>*</mirrorOf>` 把**所有**仓库
（含插件仓库）都指向 `https://maven.aliyun.com/repository/public`。它在**镜像层**里、
不在 `/root/.m2` 缓存卷里，所以改 `MAVEN_MIRROR` 一定会生效（细节见 `Dockerfile` 里的注释）。

换源（公司 Nexus / 官方 / 别的镜像）：改 `.env` 里的 `MAVEN_MIRROR`，**留空 = 官方 Central**。

**验证**（看日志，不用等构建跑完）：

```bash
# 构建日志里应该出现这一行：Maven 镜像源 = https://maven.aliyun.com/repository/public
docker compose build --progress=plain loom 2>&1 | grep -E 'Maven 镜像源|MAVEN_MIRROR 为空'

# 真正下载的时候，日志里的仓库名会是镜像的 id（loom-mirror），地址是 aliyun
docker compose build --progress=plain loom 2>&1 | grep -m3 'Downloading from'
# 期望：Downloading from loom-mirror: https://maven.aliyun.com/repository/public/...
# 如果看到的是 https://repo.maven.apache.org/maven2 → 镜像源没生效，检查 .env 是不是被写成了空值
```

#### 坑 3：npm 慢

`deploy/nginx/Dockerfile` 的 `webbuild` 阶段在装依赖前执行 `npm config set registry`，
默认 `https://registry.npmmirror.com`。改 `.env` 里的 `NPM_REGISTRY`，**留空 = 官方 npmjs**。

**验证**：

```bash
# 构建日志里应该出现：生效的 registry: https://registry.npmmirror.com/
docker compose build --progress=plain nginx 2>&1 | grep -E 'npm registry|生效的 registry'

# 或者单独把 webbuild 阶段建出来，进容器问一句（不跑 nginx 那一层）
docker build -f deploy/nginx/Dockerfile --target webbuild -t loom-web-webbuild .
docker run --rm loom-web-webbuild npm config get registry
# 期望：https://registry.npmmirror.com/
```

> 这三条都不通时先别着急改代码 —— 分别对应"服务器 Docker 配置"、"`.env` 里的一个变量"、
> "`.env` 里的另一个变量"，都不需要动仓库里的任何源文件。

### 5.2 在哪构建？—— 在服务器上，你本地什么都不用装

**本地不需要装 Docker，也不需要任何镜像。** 镜像是 `docker compose up -d --build` 时
**在服务器上**、从源码构建出来的，整个链路是：

1. 基础镜像（maven / jre / node / nginx / mysql）从 Docker Hub 拉 —— 走 §2.1 配的加速器；
2. 构建期依赖从 §5.1 的镜像源拉 —— Maven 走阿里云、npm 走 npmmirror；
3. 编译（`mvn package`、`vue-tsc + vite build`）全部发生在容器里，服务器上不需要 Java/Node/Maven；
4. 构建出来的 `loom-backend:latest` / `loom-web:latest` **只留在服务器本地的镜像库里** ——
   不推、也不需要任何镜像仓库（`docker-compose.yml` 里 `image:` 写了名字只是为了给镜像起个固定名字，
   全文没有任何 `docker push`）。

所以你要做的只有两件事：把**源码**传上去（§3），然后在服务器上敲 `docker compose up -d --build`。

**那如果服务器太慢呢？** 2 核 CPU 跑全量 Maven 编译确实不轻松（估算见 §5.4）。两条备选路线，
各有前提和代价，完整命令见 **§10.4**：

- **方案 A：本地（或任意一台装了 Docker 的机器）构建，`docker save` 打包传上去。**
  前提：本机能装 Docker Desktop、架构和服务器一致（x86_64，Windows/Mac 的 ARM 机器要额外注意）、
  `scp` 能搬得动约 500 MB 的压缩包。代价：每次升级都要重新 build + 传一遍（构建缓存带不过去），
  传完还得记得删包。
- **方案 B：GitHub Actions 构建并推到 GHCR，服务器 `docker compose pull`。**
  前提：仓库在 GitHub 上、写一个 workflow 文件、服务器能访问 `ghcr.io`（国内一般可以，慢就再配加速），
  私有仓库还要给服务器一个 `read:packages` 的 PAT。代价：多维护一套 CI 配置、把 `image:` 换成
  `ghcr.io/...` 并去掉 `build:`；好处是**以后升级只要 `pull`**，那台 2 核机器从此不编译。

> 两条路都只是"换个地方编译"，**数据（`loom-data` / `loom-mysql-data` 卷、`.env`）始终在服务器上**，
> 换构建方式不影响它们，也不会丢数据。

### 5.3 开始构建

```bash
cd /opt/loom
docker compose up -d --build
```

### 5.4 首次构建要多久（2 核 + 国内网络）

没有在 8.138.163.168 上实测过（原因见 §10.2 的说明），下面是按依赖量和 2 核算力的估算，
**前提是 §2.1 的加速器和 §5.1 的两个镜像源都已生效**：

| 阶段 | 2 核 / 国内网络 | 说明 |
| --- | --- | --- |
| 拉 5 个基础镜像（首次） | 1–3 分钟 | 加速器配对了 ~1 分钟（腾讯云内网更快）；地址不对会卡 10 分钟以上（那是坑 1） |
| 后端 `mvn package`（含依赖下载） | 2–6 分钟 | 阿里云拉 100+ 个 jar + 2 核编译 172 个 `.java`（7 个模块、约 2 万行，含 Lombok 注解处理） |
| 前端 `npm ci && npm run build` | 1–3 分钟 | npmmirror 装 `node_modules` + `vue-tsc` 类型检查 + `vite build` |
| 运行镜像里 `apt-get install git curl …` | 0.5–2 分钟 | 这一步走 **Ubuntu 官方源**（`archive.ubuntu.com`），**没有**做国内替换：能通但偏慢，属可选优化（见下） |
| 运行镜像里 `npm i -g claude-code + dsh` | 2–6 分钟 | 下载约 **0.5 GB**（claude 的 linux-x64 原生包 ~235 MB + dsh ~220 MB）后解包 2.5 万个文件；走 npmmirror。**这一层只跟版本号有关，改 Java 代码不会重下**（§10.5） |
| **合计** | **约 8–18 分钟**（首次） | 改代码重建靠层缓存 + `/root/.m2` cache mount，通常 **1–3 分钟**（装 harness 那层命中缓存） |

> 为什么没顺手把 `apt` 源也换成国内镜像？换 `sources.list` 会引入新的失败面
> （镜像缺包、签名证书过期、发行版代号对不上），而它只值一两分钟 —— 相比之下
> 关系更大的三个环节（基础镜像 / Maven / npm）都已经处理了。真嫌慢，可以在
> `Dockerfile` 的 runtime 阶段前自己加一句 sed 把 `archive.ubuntu.com` 换掉，
> 但请先确认那台机器上的镜像可用。

实测口径（想拿真数字就跑这两条）：

```bash
time docker compose build loom        # 后端：拉依赖 + 编译
time docker compose build nginx       # 前端：npm ci + vite build
```

> 机器是 2 核，构建期会把 CPU 打满，这期间别在上面跑别的重活。
> 另外别随手 `docker builder prune` —— 它会把 Maven 的 jar 缓存（`/root/.m2`）
> 和 npm 的 tarball 缓存（`/root/.npm`）一起清掉，下次构建得重新下约 0.5 GB
> （Maven 依赖 + 两个 harness CLI），2 核机器上要 8-15 分钟。
> 磁盘吃紧（§1 要求 ≥ 20 GB）时再清，清完心里有数就行。
> 嫌慢就走 §5.2 的方案 A / B。

### 5.5 看进度 / 看日志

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
   > **如果你的 `.env` 里填了 `LOOM_PLATFORM_API_KEY`（见 §4），这一步已经自动做完了**：
   > 启动时那把 Key 会被写进所有还没配 Key 的平台模型。来这一页确认一下列表显示的是
   > `Key 已配置` 就行；之后再在这里手改过的值，重启不会被环境变量冲掉。
   > 容器需要能出网访问 `https://api.deepseek.com`。Key 在库里是密文
   > （`models.api_key_cipher`），加密用的主密钥就是 `.env` 里的 `LOOM_SECRET_KEY`
   > 或数据卷里的 `/data/.secret-key` —— **别丢**。
2. 把 `.env` 里的 `LOOM_DEMO_SEED` 改成 `false`，然后 `docker compose up -d loom`
   重建后端（`restart` 不会重新读 `.env`，见 §9.9）。
   它只影响"首次启动是否建演示账号"，已经建好的账号不会被删 —— 那个账号现在就是你的管理员，
   请在「设置 → 修改密码」里换成自己的强密码。

### 6.4 三个引擎：`api-direct` 立刻可用，两个 harness 要配 Key

镜像里**已经装好** `claude` 和 `dsh`（Node 也在里面），所以管理台 → 引擎里：

- `api-direct`（`kind='llm'`）**开箱可用**：平台自己拼提示词、直接调模型 HTTP API，
  只需要 §6.3 里那把 Key，不依赖 Node，也不依赖下面任何一项；
- `dsh`、`claude-code`（`kind='cli'`）两个真 harness 现在会显示"已安装"
  （判据是 `engines.command` 的第一个 token 能在 `PATH` 上解析到可执行文件，
  见 `HarnessCommand.available()`）。**但它们多需要一层配置**：
  `.env` 里的 `ANTHROPIC_*` / `DEEPSEEK_API_KEY` 和引擎的命令行参数。

两个 CLI 引擎和 `api-direct` 的**根本区别**（这也是"为什么要装它们"的原因）：

| | `api-direct` | `dsh` / `claude-code` |
| --- | --- | --- |
| 谁在干活 | 平台：拼提示词 → 调一次模型 → 平台解析文件块 → 平台落盘 | harness 自己起 agent loop：读文件、写文件、看结果、再来一轮 |
| 有工具循环吗 | **没有**（单次模型调用） | 有（`kind='cli'` 起外部进程，见 `CliAgentAdapter`） |
| 工作目录 | 不需要 | 是站点的 `public/`，harness 直接往里写 |
| 依赖 | 一把模型 Key | 镜像里的 CLI + 凭据 + 可写的 `$HOME` |

配 Key、改命令、验证：见 **§10.5**。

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

# ⑪ 两个真 harness 装进去了（**只验"能跑"，不验"能建站"** —— 后者见 §10.5.3）
docker compose exec loom sh -c 'claude --version && dsh --version && node --version'
# 期望：2.1.201 (Claude Code) / 0.1.2-rc.1 / v22.x
# 注意：这一条不通不代表建站不通 —— api-direct 完全不依赖它们
docker compose exec loom sh -c 'command -v claude dsh node'
# 期望：/usr/local/bin/claude、/usr/local/bin/dsh、/usr/local/bin/node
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

- `Could not transfer artifact ...` / `ETIMEDOUT` / `Failed to connect ... repo.maven.apache.org`：
  构建期连不上 Maven 仓库。本套件**默认已经走阿里云**，出现这个说明镜像源没生效或那个源也不通：
  1. 先确认 `.env` 里 `MAVEN_MIRROR` 是不是被误写成空值（空 = 官方 Central，国内基本拉不动）；
  2. 换一个源试试：`MAVEN_MIRROR=https://maven.aliyun.com/repository/public`（或公司 Nexus）；
  3. 实在不行就从能出网的机器上按 §10.4 的方案 A 构建好再传。
  npm 侧同理，看 `.env` 里的 `NPM_REGISTRY`。
- **改了 `MAVEN_MIRROR` / `NPM_REGISTRY` 但构建行为没变**：这两个是 `build.args`，
  只在**重新构建时**生效，而且它们只影响"下载依赖"的那几层。确认姿势：
  ```bash
  docker compose build --progress=plain loom 2>&1 | grep -E 'Maven 镜像源|Downloading from' | head
  docker compose build --progress=plain nginx 2>&1 | grep -E 'npm registry|生效的 registry'
  ```
  日志里还是老地址，多半是 `.env` 没保存 / 改在了别的目录（compose 只读**当前工作目录**的 `.env`）。
- `npm ci` 报 `EUSAGE`：`package-lock.json` 与 `package.json` 不同步 —— 两个 Dockerfile 都写了
  `|| npm install` 兜底，会自己算一次依赖树。
- `out of memory` 出现在 maven 阶段：2 核机器同时编译前后端容易吃紧，先 `docker compose build loom`，
  再 `docker compose build nginx`，分开建。
- **临时换一次源、不想改 `.env`**：`docker compose build` 支持 `--build-arg`（会覆盖 compose 里的取值），
  但 `docker compose up --build` **没有**这个选项 —— 只想试一下就用 `build`：
  ```bash
  docker compose build --build-arg MAVEN_MIRROR= loom            # 空值 = 官方源
  docker compose build --build-arg NPM_REGISTRY= nginx
  # 等价的原生写法（不经过 compose）：
  docker build --build-arg MAVEN_MIRROR= -t loom-backend:test .
  docker build -f deploy/nginx/Dockerfile --build-arg NPM_REGISTRY= -t loom-web:test .
  ```
  试完记得 `docker compose up -d`（不是 `--build`）用刚建好的镜像起容器。

### 9.11 引擎显示「未安装」/ 跑起来报 `40012`

先分清是**哪一个**引擎：

- `dsh` / `claude-code` 显示「未安装」→ 说明容器里那个可执行文件**没解析到**。
  镜像里是装好的，所以九成是**用旧镜像起的容器**（改了 Dockerfile 但没 `--build`）：
  ```bash
  docker compose exec loom sh -c 'command -v claude dsh node; echo PATH=$PATH'
  # 期望：/usr/local/bin/claude、/usr/local/bin/dsh、/usr/local/bin/node
  docker compose up -d --build loom      # 注意是 --build，restart 不会重建镜像
  ```
  如果这三个命令**都存在**、界面仍显示未安装，那是后端进程的 `PATH` 里没有 `/usr/local/bin`
  （`engines.command` 的第一个 token 是靠 `PATH` 解析的），把它写全路径即可。
- 显示"已安装"但一运行就失败 → 不是"没装"，是**凭据或命令行参数**问题，直接看运行时报的
  输出尾部（平台会把 harness 最后 3000 字回贴给用户，也进 `docker compose logs loom`）。
  常见三种：
  1. `Not logged in · Please run /login` → `ANTHROPIC_*` 没进容器（§10.5.2 第 1 步）；
  2. 输出里有 `Permission to use Write has been denied because Claude Code is running in don't ask mode`
     → `engines.command` 的 `--permission-mode` 是**历史值 `dontAsk`**（种子默认值和启动迁移都已经是
     `acceptEdits`，只有被手工改回去才会这样），改回 `--permission-mode acceptEdits`，见 §10.5.4；
  3. `无可用模型 / model not found` → `ANTHROPIC_MODEL` 没填（默认会拿 `claude-opus-4-8`
     去问 DeepSeek，那个模型不存在）。
- 绕过界面直接调接口时后端返回 **`40012 HARNESS_NOT_INSTALLED`**：含义是"可执行文件找不到"
  （`AgentAdapterRegistry` 明确**绝不回退成直接调模型** —— 那会把"没装"伪装成"跑成功"）。

`api-direct` 完全不受这些影响：它不需要 Node、不需要任何 harness。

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
| `loom`（JVM，**不跑 harness 时**） | 1.1–1.4 GB | Xmx768 + Metaspace≤192 + 线程栈/CodeCache |
| `loom`（**跑一次 harness 时**） | 上者 **+ 400–420 MB** | 那 400 MB 是**另一个进程**（`claude` 原生二进制，或 `dsh` 那个 Node 进程），跟 JVM 一起算进同一个 cgroup（compose 限制 2.2g） |
| `nginx` | 10–30 MB | 静态文件 + 反代；compose 限制 128m |
| 系统 / page cache / Docker daemon | 剩余 | 4G 里还剩 0.7–1.5 GB，属于健康区间 |
| **合计** | **不跑 harness 约 1.6–2.1 GB；跑一个 harness 约 2.0–2.5 GB** | 2 核在"一个用户建站"的场景下 CPU 不会成为瓶颈；构建期除外 |

> **跑 harness 时为何把 `loom` 的 limit 从 1500m 提到 2200m**：harness 是**子进程**，
> 和 JVM 共享同一个 cgroup。1500m 只够 JVM 自己（最坏 1.4 GB），加上 420 MB 的 harness
> 就会先撞 limit、被 cgroup **OOM 掉整个后端**（不只是那一次运行 —— 后端一死，
> 所有在线用户的 SSE 都断）。2200m 是"JVM 1.4 + harness 0.42 + 余量"。
> 三个 limit 之和 = 1g + 2.2g + 128m = 3.3g < 4g，limit 不是预留，不会互相抢。

### 10.3 怎么量真实占用

```bash
docker stats --no-stream                       # 三个容器的 CPU / MEM 实时快照
free -h                                        # 宿主机整体
docker compose exec loom sh -c 'cat /sys/fs/cgroup/memory.current 2>/dev/null'   # 后端 cgroup 用量（字节）
```

### 10.4 不想在服务器上构建？构建好再传（可选，两种方案）

服务器的 2 核是全流程里最慢的一环（§5.4）。下面两条路都能把它从"编译机"降级成"只跑容器"，
**二选一，不用都上**。背景说明见 §5.2。

#### 方案 A：本机（任意一台装了 Docker 的机器）构建 + `docker save` + `scp`

前提：构建机能装 Docker（Windows 用 Docker Desktop 即可）、**架构必须和服务器一致**（`x86_64`；
Apple Silicon / ARM 的 Windows 机器要用 `--platform linux/amd64` 显式指定）、
`scp` 链路能搬 ~500 MB。

```bash
# ① 本机（仓库根目录；本机也要有 .env —— 构建期变量从这里读）
cd /path/to/make-your-own-web
docker compose build
docker save loom-backend:latest loom-web:latest | gzip > loom-images.tar.gz
ls -lh loom-images.tar.gz                       # 约 400–600 MB
scp loom-images.tar.gz root@8.138.163.168:/opt/

# ② 服务器
gunzip -c /opt/loom-images.tar.gz | docker load
cd /opt/loom && docker compose up -d            # ← 千万别带 --build，否则又去编译了
docker compose ps
rm -f /opt/loom-images.tar.gz                   # 传输包别留着占磁盘
```

要点：

- `docker compose up -d` **不带 `--build`** 就不会重新编译，直接用刚 `load` 进来的同名镜像
  （`loom-backend:latest` / `loom-web:latest`，和 compose 里的 `image:` 对上就行）。
- **`MAVEN_MIRROR` / `NPM_REGISTRY` 是在"构建机"上编译时就固化进镜像的**：在服务器上改这两个值
  对已 load 的镜像毫无影响。改它们要回到构建机重新 build。
- 运行时变量（`SPRING_DATASOURCE_URL`、`LOOM_*`、`TZ`…）仍然由服务器上的 `.env` 在**创建容器时**
  注入，不受影响。
- 升级 = 重新 build + save + scp + load + `up -d`（同样不带 `--build`）。

#### 方案 B：GitHub Actions 构建 → 推到 GHCR → 服务器 `pull`

前提：仓库在 GitHub 上；服务器能访问 `ghcr.io`（国内通常能通，慢的话可以给 `daemon.json`
的 `registry-mirrors` 之外再加相应的镜像代理，或用云厂商的容器镜像服务做中转）；
私有仓库还要给服务器一个只有 `read:packages` 权限的 PAT。

**① 加一个 workflow**（`.github/workflows/docker-publish.yml` —— **本套件未包含这个文件**，
需要的话自己加；它不属于部署链路，只在 CI 上跑）：

```yaml
name: build-and-push
on:
  push:
    branches: [main]
    tags: ['v*']
jobs:
  images:
    runs-on: ubuntu-latest
    permissions:
      contents: read
      packages: write            # 推 GHCR 必须要
    steps:
      - uses: actions/checkout@v4

      - uses: docker/setup-buildx-action@v3

      - uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}

      - name: backend
        uses: docker/build-push-action@v6
        with:
          context: .
          file: Dockerfile
          push: true
          tags: ghcr.io/${{ github.repository_owner }}/loom-backend:latest

      - name: web
        uses: docker/build-push-action@v6
        with:
          context: .
          file: deploy/nginx/Dockerfile
          push: true
          tags: ghcr.io/${{ github.repository_owner }}/loom-web:latest
```

**② 服务器侧改 compose**：把两个 `image:` 换成 GHCR 地址，并**去掉 `build:` 段**
（留着它，`up -d --build` 还会在本地重新编译）：

```yaml
  loom:
    image: ghcr.io/<你的账号或组织>/loom-backend:latest
    # build:                            ← 注释掉整段 build:
    #   context: .
    #   dockerfile: Dockerfile

  nginx:
    image: ghcr.io/<你的账号或组织>/loom-web:latest
    # build:
    #   context: .
    #   dockerfile: deploy/nginx/Dockerfile
```

**③ 拉取并启动**：

```bash
# 私有包才需要登录（公开包可跳过）；PAT 只需要 read:packages
echo '<你的PAT>' | docker login ghcr.io -u <你的账号> --password-stdin

cd /opt/loom
docker compose pull
docker compose up -d              # 不带 --build，用 pull 下来的镜像
docker compose ps
```

代价与注意：

- 要维护一个 workflow 文件，镜像地址从此和 GitHub 账号绑定（换仓库要改 compose）；
- 免费额度：公开仓库的 Actions 与 GHCR 存储免费，私有仓库会吃分钟数和存储配额；
- `MAVEN_MIRROR` / `NPM_REGISTRY` 在 runner（境外）上**不需要国内镜像**，留空更合适 ——
  runner 直连官方源反而更快；
- 排错要回 Actions 日志看，不再有"服务器上重新 build 一次"这种兜底手段。

> 无论走 A 还是 B，**数据卷（`loom-data` / `loom-mysql-data`）、`.env`、MySQL 数据都还在服务器上**，
> 换构建方式不会丢数据；`--build` 也从来不动卷。

### 10.5 启用真 harness（`claude-code` / `dsh`）

一句话：**镜像里已经装好了，服务器上什么都不用装**；要做的只有三件事 —— 配 Key、
确认两个引擎的启动命令（`claude-code` 的种子已经是 `--permission-mode acceptEdits`，
`dsh` 不用改）、按下面的清单验一遍。

> 想在**开发机上直接跑** `kind='cli'` 的引擎（不经过容器）？前置条件比"能编译"多四条，
> 见 §10.5.9。

#### 10.5.1 镜像里已经有什么

| 东西 | 位置 | 版本 | 说明 |
| --- | --- | --- | --- |
| Node | `/usr/local/bin/node` | 22 LTS | 从 `node:22-bookworm-slim` **COPY** 进来的（不是 `apt install nodejs`：Ubuntu 24.04 自带的 18.19 太旧，claude 的 `engines` 要求 **≥22.0.0**） |
| `claude` | `/usr/local/bin/claude` | **2.1.201** | `@anthropic-ai/claude-code`。**原生二进制**（Bun 编的，不是 JS 脚本），里面还硬链接了一份 `bin/claude.exe` 的同 inode 副本 |
| `dsh` | `/usr/local/bin/dsh` | **0.1.2-rc.1** | `@deepseek-ai/dsh`。`lib/bin.js` + `#!/usr/bin/env node`，靠上面的 node 跑 |

两个版本都在 **Dockerfile 的 `ARG`** 里钉死（`CLAUDE_CODE_VERSION` / `DSH_VERSION`，
`.env` 里同名可覆盖）。不用 `latest` 的理由：这两个 CLI 的命令行语义一直在变
（`--permission-mode` 的含义、`stream-json` 的事件名），而平台侧
`engines.command` 和 `HarnessOutputParser` 是**对着具体版本**验的；钉住以后，
"行为变了"就是一次可 review 的版本升级，而不是某天重启就悄悄不一样了。
（`dsh` 还是 rc 版，钉 rc 比钉 latest 更稳。）

**为什么基线镜像从 `eclipse-temurin:21-jre` 改成了 `21-jre-noble`**：temurin 的 21/jre
**没有 Debian 变体**（上游只有 alpine / ubi / ubuntu / windows 四类），而浮动的
`21-jre` 标签是个 SharedTag，当前同时指向 `ubuntu/resolute` 和两个 Windows 变体 ——
钉不住 OS。改成 noble（Ubuntu 24.04 LTS，glibc 2.39）之后，从 Debian 12 bookworm
（glibc 2.36）COPY 进来的 node 是"旧构建跑在新 glibc 上"，这是**安全方向**
（反过来 2.39 的构建跑到 2.35 的 jammy 上会直接 `GLIBC_2.39 not found`）。
万一哪天基础镜像又变了，构建期那句 `node --version` 会当场失败，不会拖到运行期。

#### 10.5.2 配 Key（`.env` 里 4 行，其中 1 行是必填）

```dotenv
# ① claude-code：走 Anthropic 协议 → DeepSeek 的兼容端点
ANTHROPIC_BASE_URL=https://api.deepseek.com/anthropic
ANTHROPIC_AUTH_TOKEN=sk-...          # 或 ANTHROPIC_API_KEY=sk-...，两种都行（见下）
ANTHROPIC_MODEL=deepseek-v4-flash    # ★ 必填，不是可选

# ② dsh：走 OpenAI 协议（chat/completions）→ 同一个 DeepSeek 端点
DEEPSEEK_API_KEY=sk-...              # 可以和上面那把是同一把 Key
DEEPSEEK_BASE_URL=https://api.deepseek.com
```

**这四种认证写法都实测过（claude 2.1.201 + DeepSeek 端点）**：

| 环境变量 | claude 实际发出的头 | 结果 |
| --- | --- | --- |
| `ANTHROPIC_AUTH_TOKEN` | `Authorization: Bearer <key>` | ✅ 200 |
| `ANTHROPIC_API_KEY` | `x-api-key: <key>` | ✅ 200 |
| 两个都给 | 只有 `Bearer`（AUTH_TOKEN 优先） | ✅ 200 |
| 都不给（只给 BASE_URL） | — | ❌ `Not logged in · Please run /login`，退出码 1 |

> 上表前两行是在**本机起的一个假端点**上验的（把 claude 发出去的请求头原样记下来），
> 后两列的结果又在**真实的 `api.deepseek.com/anthropic`** 上跑了一遍完整回合：
> 用 `--tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits` 让它真的写出了
> `note.txt`。DeepSeek 这个兼容端点对 `Bearer` 和 `x-api-key` **两种都认**
> （对着 `/anthropic/v1/messages` 逐个试过，都是 200）——所以两个变量都是合法的，
> 本套件默认用 `ANTHROPIC_AUTH_TOKEN`（和 DeepSeek 文档一致）。

**为什么 `ANTHROPIC_MODEL` 是必填**：claude 不认识 DeepSeek 有哪些模型，
不指它就按自己的默认名 `claude-opus-4-8` 去请求，而 DeepSeek 上不存在这个模型 → 直接被拒。
实测可用的值：`deepseek-v4-flash`（默认，快而便宜）、`deepseek-flash`（同一个模型的旧名）、
`deepseek-v4-pro`（更强更贵）。这三个在 `/anthropic/v1/messages` 和
`/chat/completions` 上都验过 200。

**改完怎么生效**：`environment:` 只在**创建容器**时注入，所以

```bash
cd /opt/loom
docker compose up -d loom      # 不用 --build：这次只改 env，镜像没变
```

#### 10.5.3 验证（从轻到重，4 步）

```bash
cd /opt/loom

# ① 两个 CLI 在容器里真的能跑（构建期已经验过一次，这是"运行期再确认一次"）
docker compose exec loom claude --version     # 期望：2.1.201 (Claude Code)
docker compose exec loom dsh --version        # 期望：0.1.2-rc.1
docker compose exec loom node --version       # 期望：v22.x

# ② 凭据真的进了容器（★ 不要把 key 打印出来，只看端点/模型/长度）
docker compose exec loom sh -c '
  echo "Anthropic 端点 = $ANTHROPIC_BASE_URL"
  echo "模型           = $ANTHROPIC_MODEL"
  echo "dsh 端点       = $DEEPSEEK_BASE_URL"
  echo "ANTHROPIC_AUTH_TOKEN 长度 = ${#ANTHROPIC_AUTH_TOKEN}"
  echo "ANTHROPIC_API_KEY    长度 = ${#ANTHROPIC_API_KEY}"
  echo "DEEPSEEK_API_KEY     长度 = ${#DEEPSEEK_API_KEY}"'
# 期望：三个长度里至少有一把 > 0（AUTH_TOKEN 或 API_KEY 任一 + DEEPSEEK_API_KEY）；
#       全是 0 说明 .env 没填，或者填了但没 `up -d` 重建容器（env 只在创建时注入）

# ③ 真跑一次：让 claude 在临时目录里写一个文件（最接近"用户点发送"的验证）
docker compose exec loom sh -c '
  cd /tmp && rm -rf harness-check && mkdir harness-check && cd harness-check
  claude -p --output-format stream-json --verbose --tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits --strict-mcp-config "在当前目录新建 note.txt，内容写 hello，然后回复完成" > out.jsonl 2>&1
  echo "--- 结果行 ---"; tail -n 1 out.jsonl
  echo "--- 产物 ---"; cat note.txt'
# 期望：结果行里 "is_error":false，并且 cat 出 hello
# 这一步同时验证了 4 件事：端点可达、Key 有效、模型名对、**它真的能写文件**

# ④ dsh 也一样（它第一次会先搭出 profile，见 10.5.5）
docker compose exec loom sh -c '
  cd /tmp && rm -rf dsh-check && mkdir dsh-check && cd dsh-check
  dsh --profile headless "在当前目录新建 note.txt，内容写 hello，然后回复完成"
  echo "--- 产物 ---"; cat note.txt'
# 期望：stdout 打出它的一句话总结，cat 出 hello（推理过程走 stderr）
# 第一次跑慢一些：要先在 ~/.dsh/profiles 里搭出 headless profile
```

第 ③④ 步是**唯一能证明"引擎真的能用"的验证**：只 `--version` 通了，
可能 Key 是错的、模型名是错的 —— 平台那边的表现会一样是一句"运行失败"（退出码非零 +
输出尾部里那句 `401` / `model not found`），而不是构建期那种显式提醒。

顺带记一句**零改动不一定失败**：`exit==0` 且解析出了 assistant 正文时，那是**合法的对话轮**
（用户只发一句「你好」，harness 本来就一个文件都不该改），平台会推一张「本轮没有改动文件」的卡
然后正常结束；只有"退出码非零"或"既没改文件、也没说话"才报错并回贴输出尾部。

#### 10.5.4 引擎命令行：种子已经是 `acceptEdits`，别改回去

`engines.command` 是数据库里的一列，管理员在**管理台 → 引擎 → 编辑**里改，
**不用重建镜像**（改完下一次运行就生效）。种子默认值（`CatalogService.defaultEngines()`）
现在就是下面这条（`--effort medium` 也是实测出来的：同一个建站需求 302 秒 → 86.6 秒）：

```
claude -p --output-format stream-json --verbose --effort medium --tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits --strict-mcp-config --settings {settings}
```

**需要确认的只有一件事：`--permission-mode` 是 `acceptEdits`，没有被改回 `dontAsk`。**

为什么不能用 `dontAsk` —— 下面是当初的实测，**留作反例证据（历史值，不是当前默认值）**
（claude 2.1.201，`--tools "Read,Write,Edit,Glob,Grep"`）：

| 权限模式 | 目录**内**写 `note.txt` | 目录**外**写绝对路径 | 结论 |
| --- | --- | --- | --- |
| `dontAsk`（历史值） | ❌ `Permission to use Write has been denied because Claude Code is running in don't ask mode` | ❌ | **不能用**：连站点目录里都写不进去，一轮下来必然"没有改动任何文件" |
| `dontAsk` + `--allowedTools "Read,Write,Edit,Glob,Grep"`（历史值，试过） | ✅ | ⚠️ **✅ 也写了**（跑出工作目录，写到 /tmp 里成功） | 不能用：把"站外写入被拒"这条防线拆了 |
| **`acceptEdits`（当前默认值）** | ✅ | ❌ `Claude requested permissions to write to …, but you haven't granted it yet` | ✅ **正确**：站内能写、站外仍然拒绝 |

一句话记住方向：**`dontAsk` 是"什么都不放行"（连自己的站点都写不进去），`acceptEdits` 才是
"站点目录内放行、目录外拒绝"。** 所以把 `acceptEdits` 换成 `dontAsk` 不叫收紧，那是把引擎弄坏。
反过来说，**旧说法里那句「把 `dontAsk` 换成 `acceptEdits` 等于把整台机器交出去」方向是反的**：
`acceptEdits` 正是现在的默认值，站外写入依旧被拒 —— 边界是工作目录（cwd 就是站点 `public/`），
外面还有 `--tools` 白名单和 `{settings}` 里的 `deny` 列表两道。

> 平台每轮下发的 `{settings}` 里 `permissions.defaultMode` **现在也是 `acceptEdits`**
> （`HarnessSandbox.SETTINGS_JSON`），和命令行一致。两处都改成 `acceptEdits` 之前，
> 曾经拿它测过优先级：同一个命令里 flag 给 `acceptEdits`、settings 写 `dontAsk`，
> claude 的 init 行报告 `permissionMode = acceptEdits`，站内写入成功 —— 也就是说
> "第二把锁"在**模式**这一项上会被命令行覆盖。而 settings 里的 `permissions.deny`
> **是生效的**（同一轮实测：把 `Write`、`Glob` 写进 deny，`--tools` 里仍然列着它们，
> 但 init 行的工具集只剩 `Edit, Grep, Read`）。所以要收紧就动 `deny` 列表，别指望 `defaultMode`。

> **★ 抄命令时别只抄前半截**：`HarnessSandboxCommandMigration` 每次启动都会把
> **逐字等于历史默认值**的 command **升级成上面那条收紧后的 `acceptEdits` 版本**。
> 它认的历史默认值一共四条：最初那版裸的
> `claude -p --output-format stream-json --verbose --permission-mode acceptEdits`
> （没有 `--tools` / `--settings`，等于没有白名单）、两版 `dontAsk`（不带 / 带 `--effort`）、
> 以及加了 `--effort` 之前的 `acceptEdits` 版。上面那条完整命令和它们**都不相等**，
> 所以不会被迁移改到；但如果你手抄成其中任何一个历史串，下次重启就会被迁移改写。
> 判定逻辑见 `HarnessSandboxCommandMigration`（只动"逐字等于历史默认值"的行）。

**改命令的两种方式**（二选一，效果一样；`engines` 表里 `command` 是普通列）：

```bash
# 方式 A：管理台 → 引擎 → 编辑 → 改「启动命令」→ 保存（推荐，有审计）
# 方式 B：直接改库（换机器/重建环境时好脚本化；注意 `-T` 是给管道用的）
cd /opt/loom
docker compose exec -T mysql sh -c 'mysql --user=root --password="$MYSQL_ROOT_PASSWORD" loom' <<'SQL'
UPDATE engines
   SET command = 'claude -p --output-format stream-json --verbose --effort medium --tools "Read,Write,Edit,Glob,Grep" --permission-mode acceptEdits --strict-mcp-config --settings {settings}'
 WHERE id = 'claude-code';
SELECT id, command FROM engines;
SQL
```

改完**不用重启、不用重建镜像**：下次运行读的就是库里的值（`CliAgentAdapter` 每次运行都重新解析命令）。
种子语义是"只补缺不覆盖"（`CatalogService.seedMissing()`），所以重启不会把你的修改冲掉。

**另一个坑（谁都别加）：`--bare`。** 帮助里写它"strictly ANTHROPIC_API_KEY"，很容易被理解成
"容器里必须加"。实测结论相反：

- `--bare` **不影响**环境变量鉴权 —— 只给 `ANTHROPIC_AUTH_TOKEN` 也能跑通（发的是 Bearer）；
  它禁掉的是 OAuth / keychain 那两条路，我们本来就没有；
- 但 `--bare` 会把工具集**砍到只剩 `Edit` 和 `Read`**（同一个命令，非 bare 时是
  `Edit,Glob,Grep,Read,Write` 五个）—— **`Write` 没了，等于这个引擎写不出新文件**。
  它还会跳过 hooks / CLAUDE.md 自动发现等。

结论：**容器里不加 `--bare`**。想要"跳过 hooks"这个安全收益，用
`--setting-sources`/清空 `~/.claude/settings.json` 之类的办法，不要拿工具集去换。

`dsh` 的命令行**不用改**：`dsh --profile headless {prompt}` 本身就是"跑起来再说"，
它的限制在 dsh 自己的沙箱里（见 10.5.6）。

#### 10.5.5 `dsh` 第一次运行会写什么（要不要预置 profile）

**不需要预置**。容器里第一次跑 `dsh --profile headless` 时会：

1. 在 `$DSH_HOME/profiles/headless/` 搭出 profile：
   `package.json`（`bundles: [dsh-base, dsh-headless]`，`dependencies: {}`）、
   `cordis.yml`、`cordis.patch.yml`、`pnpm-workspace.yaml`；
2. 在 `$DSH_HOME/profiles/node_modules/` 里给"镜像中那一份 dsh 的整棵依赖树"
   **建软链**（不是下载），同一流程还会给 profile 建 `node_modules` 投影；
3. 然后挂载 `dsh-base + dsh-headless` 两棵 bundle 跑那一次性任务。

**全程不需要网络，也不需要 `pnpm install`**（profile 的 `dependencies` 是空的，
包都指向镜像里已有的那份）。所以"每次重建容器都要重新初始化"的代价是**毫秒级**。

- `$DSH_HOME` **留空即可**：`CliAgentAdapter` 起 harness 进程时，如果发现 `DSH_HOME`
  没被显式设置（空串也算没设，compose 里就是 `${DSH_HOME:-}`），会注入
  `{LOOM_DATA_DIR}/.dsh`（容器里 = `/data/.dsh`）。这么做的理由：
  ① 只依赖数据目录可写，**不依赖 `$HOME` 可写**（本机实测 `$HOME` 不可写时 dsh 直接
  `EPERM` 退出：`Error: EPERM: operation not permitted, open '…\.dsh\profiles\headless\cordis.yml'`）；
  ② profile 跟着 `loom-data` 卷走，容器重建后还在；
  ③ 和 `.secret-key`、`workspaces/` 同处一个可备份的位置。
  - 管理员显式设了 `DSH_HOME` 就**原样尊重**，平台不覆盖；那种目录要自己确认对 uid 1001 可写。
- `$HOME` 仍然必须是可写的：**claude-code 要往 `~/.claude.json`、`~/.claude/` 写**。
  镜像里 `HOME=/home/loom`，属主 `1001:1001`，Dockerfile 里除了 `useradd --create-home`
  还额外 `stat` 断言了一遍（构建期就失败，不留隐患）。
- **不需要** `settings.yaml`：dsh 的默认模型在组合里写死是
  `provider: deepseek-official, model: deepseek-v4-flash`，Key 由
  `apiKeyEnv: DEEPSEEK_API_KEY` 从**环境变量**取。所以只要给 `DEEPSEEK_API_KEY`，
  开箱就能跑（`model` 名字不想要的话，在 `$DSH_HOME/settings.yaml` 里放一节
  `agent-default-model:` 覆盖 —— 那是 dsh 自己的设置文档，和本套件无关）。

**失败时平台会补一段"怎么办"**：harness 退出码非零、且输出里出现权限特征
（`EPERM` / `EACCES` / `Permission denied` / `operation not permitted`）或 harness
家目录路径（含 `.dsh` / `.claude`）时，`HarnessHints` 会在错误消息**末尾**追加四条
可执行建议（数据目录可写 / harness 主目录可写 / Windows 建软链需要开发者模式 /
可以换 api-direct 引擎），原文仍然保留。判定详见
`loom-agent/src/main/java/com/loom/agent/adapter/HarnessHints.java`。

> 本机验证的边界（诚实说明）：这台开发机是 Windows，`dsh` 建软链那一步会
> `EPERM`（NTFS 上非管理员/未开开发者模式建不了 symlink/junction，本机 `mklink /J`
> 同样 Access denied）。**Linux 容器里这一步是普通 `symlink()`，任何用户都能做**，
> 所以上面第 2 步在服务器上不会失败。我们真正**跑到**的是第 1 步（profile 的四个
> 脚手架文件，已核对内容）和第 3 步之前的中止；第 2、3 步是按源码和运行日志确认的。

#### 10.5.6 `dsh` 的沙箱边界是什么

管理台里 `dsh` 这一行标的是 **`sandboxed=true`** +「受限 · 只能改站点目录，但可以执行命令」
（`EngineSandbox.of` 推导出来的两列，不落库）。这张表要**三态一起看**，别只看一个 `false`：

| 引擎 | `sandboxed` | `sandboxNote` |
| --- | --- | --- |
| `claude-code` | `true` | 受限 · 只给文件工具、不能执行命令 |
| `dsh` | `true` | 受限 · 只能改站点目录，但可以执行命令 |
| `api-direct`（`kind='llm'`） | `false` | `null` —— 不涉及（没有子进程，界面不显示） |
| 其它管理员自己加的 `cli` | `false` | 未限制 · 平台没有下发限制参数 |

> 这个字段以前只有一个 boolean，`dsh` 因此被判成 `sandboxed=false`，界面照着它的命令配置
> 报「不受沙箱限制，运行时可访问整台机器的文件」—— **那是修掉的线上误报，别按它理解**。
> 真实情况是 dsh 自己在报 `[sandbox: file access denied under workspace-write mode]`。

准确的说法是：

- 它的**命令里没有任何限制参数**（对比 `claude-code` 有 `--tools` / `--permission-mode`
  / `{settings}` 三道），所以平台**没有给它下发工具白名单** —— 这一条仍然成立；
- 但 dsh 自己**自带文件写入沙箱**：`dsh-base` 的 `sandbox-policy` 默认
  `mode: workspace-write`（可用 `DSH_PERMISSION_MODE` 覆盖）、`workspaceRoot` = 进程的
  `process.cwd()`（平台给的就是站点 `public/`），越界动作走 approval 策略 —— 一次性
  headless 模式没有界面可问，等于**拒绝**；
- 它**能执行命令**：没有 `--tools` 那种"连 Bash 都没有"的约束。所以平台能保证的是
  "**写不出站点目录**"，**不是**"什么都不能干" —— 风险是"能在服务器上跑命令"，
  而不是旧说法里那句"能改整台机器的文件"（那句来自 `sandboxed=false` 时期的误报）；
- 平台侧还有两道事后核查：`WorkspaceDiff`（这一轮到底改了哪些文件：**三路并集** =
  文件系统快照 ∪ `git status` 脏文件 ∪ `HEAD` 变化带来的新提交）和
  `OutsideChangeGuard`（站外被改动 → 记 ERROR 并让这次运行失败）。

**真正的隔离边界是容器本身**：dsh 看到的是容器内的文件系统（`/data` 站点目录、
`/usr/local/lib/node_modules`、`/home/loom`…），看不到宿主机。所以：

- 别给它 `--privileged`、别挂宿主机的敏感目录（本套件只挂了 `loom-data`）；
- 容器里那个 Key 能被 harness 读到 —— 它就在进程环境里，这是**设计**（harness 要出网）；
- 容器里没有 shell 工具链之外的敏感数据，`/data` 里最值钱的是 `/data/.secret-key`
  和别人的站点源码 —— 想进一步收紧，就在 dsh 的命令里也加上
  `--profile headless --patch` 之类的 dsh 侧白名单（需要按 dsh 文档自己写），
  或者干脆只启用 `claude-code`。

> **"别人的站点源码"这一条要说透**：`/data/workspaces/<siteId>/public` 全是**兄弟目录**，
> 同一个 uid（1001）、同一块卷。dsh 能 `cat ../<别的siteId>/public/index.html`，
> 也能写进去。平台现在跑完会核一遍（跨站点告警，`grep '★'` 能看到，但不判失败），
> **但它不阻止、也不回滚**。多用户 / 多租户部署前请读 README 的「四.5 安全边界」一节
> 与下面的附录 B 开头那段。

**未验证项（如实列在这里，不假装验过）**：dsh 的 Linux 文件沙箱用 landlock
（依赖内核 ≥5.13 且 Docker 的默认 seccomp 配置文件放行相关系统调用）。
Docker 新版本默认放行，但**本机没有 Docker，无法实测**。如果 §10.5.3 第 ④ 步报
landlock/权限类错误，可以先给这个服务加 `security_opt: ["seccomp=unconfined"]`
（会削弱整体隔离，请只在确认是这个原因时加），或改用 `claude-code` 引擎。

#### 10.5.7 代价：镜像体积、内存、并发

**镜像体积（**实测 + 估算**，注意：开发机没有 Docker，没有真的 `docker build` 过）**：

| 新增内容 | 体积 | 依据 |
| --- | --- | --- |
| Node 22 运行时（`node` + npm） | ≈ 130 MB | 从 `node:22-bookworm-slim` COPY；只留 node 与 npm（corepack 已删） |
| `@anthropic-ai/claude-code` | ≈ 235 MB | 平台原生二进制 ~230 MB，`install.cjs` 用**硬链接**放到 `bin/claude.exe`，只有一份实体（本机 `fsutil hardlink list` 确认两个路径同一个 inode） |
| `@deepseek-ai/dsh` | ≈ 222 MB | 纯 JS，24945 个文件（本机实测目录大小） |
| npm 缓存 | 0（进镜像的部分） | 挂在 `--mount=type=cache,target=/root/.npm` 上，**不进镜像层**；但它会占构建机磁盘约 0.5 GB |
| **合计** | **≈ +0.55–0.6 GB** | 比"预计 +200–400 MB"要高：主要是两个 CLI 各自的 200+ MB 原生/JS 负载 |

> 所以构建机/服务器的磁盘按 §1 的 ≥20 GB 仍然够，但 `docker builder prune`
> 之后重建要重新下这 0.5 GB（走 npmmirror 一般 1–3 分钟）。镜像体积只影响
> **拉取/推送/磁盘**，不影响运行期内存。

**内存与并发（2 核 4G）**：

- 一次 harness 运行的峰值 ≈ **400–420 MB**（`claude` 是原生二进制；`dsh` 是 Node 进程
  加载 2 万多个 JS 文件，两者量级相当）；
- 它和 JVM 在**同一个 cgroup**，所以 `loom` 的 limit 从 1500m 提到了 **2200m**
  （理由和算式见 §10.2）；
- **一台 2 核 4G 上，同一时刻只该跑 1–2 个 harness**：1 个稳定，2 个会到
  2.0–2.5 GB RSS、CPU 也吃满；3 个以上既可能 OOM，又会让单次运行慢到
  撞上 `run-timeout-seconds`。
  限制手段：引擎是全局开关（管理台 → 引擎），要按用户限流得靠
  `harness` 相关的并发设置或在 Nginx 层做限速；
- 建议把 `app_settings.run-timeout-seconds` 设置在 **300–600 秒**（默认值见设置页），
  真 harness 比 `api-direct` 慢得多（多轮工具调用），超时太短会频繁误杀。

#### 10.5.8 想回退 / 想只留一个引擎

- **只想用 `api-direct`**：把 `.env` 里 `ANTHROPIC_*` / `DEEPSEEK_API_KEY` 留空，
  管理台 → 引擎里把 `dsh` / `claude-code` 停用即可。镜像里的 CLI 留着不占内存
  （只是磁盘上多了 0.5 GB），不影响 `api-direct` 的**任何**行为 ——
  `api-direct` 不依赖 Node，走的是平台自己的 HTTP 客户端。
- **想把镜像重新瘦回去**：删掉 Dockerfile 运行阶段里从 `COPY --from=node:22-bookworm-slim`
  到 `RUN npm install -g …` 那一段即可（`HOME` 断言和 `~/.claude`、`~/.dsh` 预建
  也可以一起去掉）。

#### 10.5.9 在**本地开发机**上跑 `kind='cli'` 引擎：多出来的四条前置条件

上面的 §10.5.1–§10.5.8 说的是**容器里**：镜像已经把 Node 和两个 CLI 装好了，服务器上什么都不用装。
但"能编译、能起后端、能打开页面"和"`cli` 引擎能真的跑一次"是两件事 —— 后者在**开发机**上还需要下面四条。
（三份主文档的「快速开始 / 前置条件」停在这一层：JDK / Maven / MySQL / Git —— 那是**建站链路的最低要求**；
`api-direct` 也确实不需要 Node。）

1. **Node ≥ 22。** `@anthropic-ai/claude-code` 的 `package.json` 里 `engines.node` 要求 `>=22`
   （`dsh` 是 `#!/usr/bin/env node` 的 JS 包，同样靠它）。版本低了 claude 要么装不上
   （npm 报 `EBADENGINE` / `Unsupported engine`，`npm i -g` 默认只是警告），要么跑起来就挂，
   平台侧只看得到"退出码非零 + 输出尾部里那段 Node 版本的报错"，很容易被误判成"模型不行"。
   先验一下：
   ```powershell
   node --version      # 期望 v22.x 或更高
   ```
2. **两个 CLI 全局装，版本和镜像钉成一致**（平台是**对着这两个版本**验的命令行语义与
   `stream-json` 事件名，别随手升到 latest）：
   ```powershell
   npm i -g @anthropic-ai/claude-code@2.1.201 @deepseek-ai/dsh@0.1.2-rc.1
   claude --version    # 期望 2.1.201 (Claude Code)
   dsh --version       # 期望 0.1.2-rc.1
   ```
3. **Windows 上 `dsh` 首次运行要建符号链接 → 需要开发者模式或管理员权限。**
   它第一次跑会在 `$DSH_HOME/profiles/node_modules`（默认 `{数据目录}/.dsh/profiles/node_modules`）
   里给全局那份依赖树建 symlink / junction，普通用户权限不够会 `EPERM` 退出
   （报错形如 `Error: EPERM: operation not permitted, open '…\.dsh\profiles\headless\cordis.yml'`）。
   任选一条：
   - 设置 → 隐私和安全性 → **开发者模式** 打开（推荐，一次搞定）；
   - 或者用**管理员**终端跑一次后端（profile 建好之后就不再需要了）；
   - 或者干脆只用 `claude-code` / `api-direct`（见 §10.5.8）。
   **Linux 容器里没有这个问题**：那一步就是普通 `symlink()`，任何用户都能做 ——
   容器里"不需要开发者模式"和本机"需要"并不矛盾，§10.5.5 末尾"本机验证的边界"说的就是这件事。
4. **`DSH_HOME` 必须落到可写目录**：**留空即可**，平台会注入 `{LOOM_DATA_DIR}/.dsh`
   （见 §10.5.5）。显式设了就要自己确认那个目录对当前用户可写，否则同样是 `EPERM`。

**缺第 1/2 条是什么表现（别误判成"没配 Key"）**：命令的第一个 token 靠 `PATH` 解析，
解析不到时 `CliAgentAdapter.available()` 为 `false`（管理台 → 引擎里这一行显示「未安装」），
真去跑则返回 **`40012 HARNESS_NOT_INSTALLED`**，消息里带着那条命令本身 ——
平台**绝不回退成直接调模型**，否则"没装"会被伪装成"跑成功"，还悄悄花掉 Key 的钱。
容器里的同类排查见 §9.11。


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
| 命名卷 `loom-data` | `/data`（`loom`，读写） | 后端 | `.lock`、`.secret-key`、`workspaces/{siteId}/`、`deploy/s/{slug}/`、`deploy/.staging/`、`.dsh/`（harness 家目录，见下面两行） |
| 命名卷 `loom-data` | `/data`（`nginx`，**只读**） | Nginx | 只读 `/data/deploy/s/{slug}/`（HTTP 路径 `/s/{slug}/…`） |
| 命名卷 `loom-mysql-data` | `/var/lib/mysql` | MySQL | 数据库文件 |
| `./deploy/nginx/nginx.docker.conf` | `/etc/nginx/nginx.conf`（只读） | Nginx | 容器版配置（改完 `restart nginx` 即生效） |
| 镜像内 `/app/loom.jar` | 同左 | 后端 | Spring Boot fat jar（构建产物） |
| 镜像内 `/usr/share/nginx/html/` | 同左 | Nginx | 前端 `dist`（构建产物） |
| 镜像内 `/usr/local/bin/node` | 同左 | harness | Node 22（从 `node:22-bookworm-slim` COPY） |
| 镜像内 `/usr/local/bin/claude` | 同左 | 后端→子进程 | claude-code 2.1.201（原生二进制，`--tools` 白名单由 `engines.command` 决定） |
| 镜像内 `/usr/local/bin/dsh` | 同左 | 后端→子进程 | dsh 0.1.2-rc.1（`lib/bin.js`，靠上面的 node 跑） |
| `/home/loom/.claude`、`/home/loom/.claude.json` | 同左（`loom`，读写，**不进卷**） | claude | 会话记录/项目状态；可随时重建，不需要备份（§docker-compose.yml 里说明了为什么不留卷） |
| 命名卷 `loom-data` | `/data/.dsh`（= `$DSH_HOME`，`loom`，读写） | 后端→dsh | **默认位置**：`DSH_HOME` 留空时平台注入 `{LOOM_DATA_DIR}/.dsh`；里面是 `profiles/headless/` 与 `profiles/node_modules/` 软链。跟着卷走，容器重建后还在 |
| `/home/loom/.dsh` | 同左（`loom`，读写，**不进卷**） | dsh | 只有**显式**把 `DSH_HOME` 指回这里才会用；属于"能重建就别持久化"的那类 |

URL → 磁盘的完整链条（已对着代码核过）：

```
GET /s/real-ai/index.html
  → nginx: location /s/ { root /data/deploy; }
  → 磁盘  /data/deploy/s/real-ai/index.html
  → 也就是后端 WorkspaceStore.deployRoot() = {LOOM_DATA_DIR}/deploy/s
        + Deployment.entryPath = "s/<slug>/index.html"
```

## 附录 B：安全加固（可选，但建议）

> **⚠ 多用户部署前必读**：README 的 [「四.5 安全边界：容器挡住什么、挡不住什么」](../README.md#四五-安全边界容器挡住什么挡不住什么)。
> 最短结论：**容器挡住"打到宿主机"，没挡住"站点之间互相看见"**。所有站点的工作区是同一块
> `loom-data` 卷上的兄弟目录、harness 以同一个 **uid 1001** 跑，`cwd=public/` 只是"从哪开始"、
> **不是沙箱** —— `dsh` 能读也能改**别人**的站点源码（`claude-code` 的 Read/Write 出不了自己的
> workspace，但那是 CLI 的约定，不是内核限制）。
> 跨站点篡改现在**会被记下来**（ERROR 日志带 `★` + 一条 `failed` 的 check 事件，
> `docker compose logs loom | grep '★'`），**但不会自动回滚、也不会让那一轮失败**。
> 不同租户互不信任时，要么上真隔离（mount namespace / 独立 uid + ACL / 一次性容器，代价见 README 那三条），
> 要么至少只启用 `claude-code`（没有 Bash）并保持自助注册关闭（默认就是关的）。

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
