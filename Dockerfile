# syntax=docker/dockerfile:1
# =============================================================================
#  织站 / Loom —— 后端镜像（多阶段构建）
#
#  目标机（8.138.163.168，2 核 4G）**没有 Java / Maven**，所以编译全部发生在
#  builder 阶段；运行镜像里只有 JRE + 一个 fat jar，没有 maven、没有源码。
#
#  构建（在仓库根目录，也就是本文件所在目录）：
#      docker build -t loom-backend:latest .
#  或者交给 compose（推荐，两个镜像一起建）：
#      docker compose build loom
#
#  两个阶段：
#      builder  maven:3.9-eclipse-temurin-21  →  /build/loom-boot/target/loom.jar
#      runtime  eclipse-temurin:21-jre-noble  →  /app/loom.jar + Node + claude/dsh
#
#  ★ 运行镜像里**有 Node 和两个真 harness**（claude / dsh），这是 kind='cli' 的两个引擎
#    能真正跑起来的前提。为什么不是 apt install nodejs、为什么从 node:22-bookworm-slim
#    COPY 进来、版本怎么钉、装完怎么验证 —— 全在运行阶段的注释里，改之前先读完。
#    构建期新增两个 build args（compose 和 .env.example 里都有同名入口）：
#        NPM_REGISTRY       npm 镜像源（默认 npmmirror，传空 = 官方 registry.npmjs.org）
#        CLAUDE_CODE_VERSION / DSH_VERSION   两个 CLI 的钉死版本
#    harness 的**凭据不在这份文件里**：容器启动时用环境变量注入（见 docker-compose.yml
#    的 ANTHROPIC_* / DEEPSEEK_*）。镜像里一个 key 都不许有。
#
#  关于仓库里的 maven-local-settings.xml 与 .m2repo/：
#  **不在容器里用**。那个 settings.xml 把 <localRepository> 写死成
#  D:/develop/agent/make-your-own-web/.m2repo —— 容器里没有这个路径，也不该把
#  宿主机的离线仓库塞进镜像（平台不同、体积大、还会让构建结果依赖构建机的缓存）。
#  容器里用的是下面 ① **现生成**的一份最小 settings.xml（只写 <mirror>，不碰
#  localRepository），默认指向阿里云公共仓库（国内服务器上比中央仓库快一个数量级）；
#  下载下来的 jar 交给 BuildKit cache mount 兜住。
#
#  想换成官方源 / 公司 Nexus：
#      docker build --build-arg MAVEN_MIRROR= -t loom-backend:latest .        ← 空值 = 官方
#      docker compose build loom          ← 走 .env 里的 MAVEN_MIRROR（见 .env.example）
# =============================================================================


# ---------------------------------------------------------------- 构建阶段
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build

# ① Maven 仓库镜像（默认阿里云；传 --build-arg MAVEN_MIRROR= 空值即回官方中央仓库）
#
#  ★ settings.xml 为什么不放进 /root/.m2（这是最容易踩的坑）：
#    下面两条 mvn 都带 `--mount=type=cache,target=/root/.m2`，那个目录在构建时会被
#    BuildKit 的缓存卷**整个盖住** —— 用 COPY 把 settings.xml 放到 /root/.m2/ 会被缓存卷
#    遮掉（构建时看不见，还可能读到上一次构建残留的旧文件）；反过来，把 settings 写进
#    缓存卷（在带 mount 的 RUN 里生成）又会让它跨次构建赖着不走，改了 MAVEN_MIRROR
#    却"没生效"就是这么来的。
#    所以这里把它生成在 /build/.m2-settings.xml —— 普通镜像层，ARG 一变这一层就自动失效
#    重建；缓存卷里只留 repository/ 里的 jar。职责分开：**配置跟 ARG 走，jar 跟缓存走**。
#    下面两条 mvn 都用 `-s /build/.m2-settings.xml` 显式指过来；-s 的优先级高于用户级
#    settings，所以即便缓存卷里躺着一份旧的 /root/.m2/settings.xml 也影响不到这次构建。
#
#  ★ <id> 固定写成 loom-mirror：Maven 会把"这个 jar 是从哪个 repository id 下的"记进本地
#    仓库的 _remote.repositories，id 稳定、只换 <url> 就不会触发重新下载。
#
#  ★ 空值 = 官方源：MAVEN_MIRROR 为空时干脆不写 <mirrors> 段，Maven 自然回落到官方中央仓库。
ARG MAVEN_MIRROR=https://maven.aliyun.com/repository/public

RUN set -eu; \
    { \
      echo '<?xml version="1.0" encoding="UTF-8"?>'; \
      echo '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"'; \
      echo '          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"'; \
      echo '          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 https://maven.apache.org/xsd/settings-1.0.0.xsd">'; \
      if [ -n "${MAVEN_MIRROR:-}" ]; then \
        echo '  <mirrors>'; \
        echo '    <mirror>'; \
        echo '      <id>loom-mirror</id>'; \
        echo '      <name>loom build mirror</name>'; \
        echo "      <url>${MAVEN_MIRROR}</url>"; \
        echo '      <mirrorOf>*</mirrorOf>'; \
        echo '    </mirror>'; \
        echo '  </mirrors>'; \
      fi; \
      echo '</settings>'; \
    } > /build/.m2-settings.xml; \
    if [ -n "${MAVEN_MIRROR:-}" ]; then \
      echo "[build] Maven 镜像源 = ${MAVEN_MIRROR}"; \
    else \
      echo '[build] MAVEN_MIRROR 为空 → 使用 Maven 官方中央仓库'; \
    fi; \
    cat /build/.m2-settings.xml

# ② 依赖图层：只拷 pom（7 个模块的 pom 一个都不能少，Maven 要靠它们算依赖树）。
#    源码改动不会击穿这一层，二次构建能省掉几分钟的下载时间。
COPY pom.xml            ./
COPY loom-common/pom.xml loom-common/
COPY loom-user/pom.xml   loom-user/
COPY loom-agent/pom.xml  loom-agent/
COPY loom-deploy/pom.xml loom-deploy/
COPY loom-site/pom.xml   loom-site/
COPY loom-admin/pom.xml  loom-admin/
COPY loom-boot/pom.xml   loom-boot/

# ③ 依赖预拉取
#     -DexcludeGroupIds=com.loom：兄弟模块此时还没有编译产物，跳过它们（否则必然报
#       "Could not resolve dependencies ... com.loom:loom-common:2.0.0-SNAPSHOT"）。
#     `|| true`：这一层**只是预热**，插件解析失败也不该让整个构建挂掉 ——
#     下面真正的 package 会把缺的东西补下来（只是慢一点，不会错）。
#     --mount=type=cache：把 m2 仓库留在构建机缓存里，跨次构建复用（不进镜像）。
#     -s：用 ① 生成的那份 settings.xml，镜像源就是在这一步开始生效的。
#     顺手把缓存卷里可能残留的 /root/.m2/settings.xml 删掉：-s 已经压过它，但留着只会
#     让人排查"镜像源怎么没生效"时看错文件。
RUN --mount=type=cache,target=/root/.m2 \
    rm -f /root/.m2/settings.xml && \
    mvn -B -ntp -s /build/.m2-settings.xml \
        -DskipTests -DexcludeGroupIds=com.loom dependency:go-offline || true

# ④ 源码（含 src/test：-DskipTests 只是不跑测试，仍然要编译测试源码）
COPY loom-common/src loom-common/src
COPY loom-user/src   loom-user/src
COPY loom-agent/src  loom-agent/src
COPY loom-deploy/src loom-deploy/src
COPY loom-site/src   loom-site/src
COPY loom-admin/src  loom-admin/src
COPY loom-boot/src   loom-boot/src

# ⑤ 编译打包。产物名由 loom-boot/pom.xml 的 <finalName>loom</finalName> 决定：
#    loom-boot/target/loom.jar（spring-boot-maven-plugin 已 repackage 成可执行 jar）
#    -s 同上：镜像源在编译期同样生效（缺的依赖会在这一步补齐）。
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -s /build/.m2-settings.xml -DskipTests package


# ---------------------------------------------------------------- 运行阶段
#
#  ★ 基线为什么从浮动的 `21-jre` 钉成 `21-jre-noble`（已核实，不是猜的）：
#    ① temurin 的 21/jre **没有任何 Debian 变体** —— 上游 adoptium/containers 仓库里
#       21/jre/ 下只有 alpine、ubi、ubuntu、windows 四类，所以"和 Debian 版本匹配"
#       这件事在 temurin 这侧根本不成立，能对齐的只有 glibc 的新旧方向。
#    ② 浮动的 `21-jre` 是个 SharedTag：官方 manifest（docker-library/official-images 的
#       library/eclipse-temurin）里它同时挂在 21/jre/ubuntu/resolute 和两个 Windows 变体上。
#       "resolute" 跟着 Ubuntu 发行版往前走，钉不住 OS。
#    ③ 这里钉 noble = Ubuntu 24.04 LTS（glibc 2.39）。下面 COPY 进来的 node 来自
#       Debian 12 bookworm（glibc 2.36）：**旧的 glibc 构建跑在更新的 glibc 上是安全的，
#       反过来不行**（jammy 是 2.35，比 node 需要的 2.36 还旧，所以不能选 jammy）。
#    ④ 万一下次有人把基础镜像换掉、glibc 反而变旧了，构建期那句 `node --version`
#       会当场失败 —— 不让它拖到运行期才炸。
FROM eclipse-temurin:21-jre-noble AS runtime

LABEL org.opencontainers.image.title="loom-backend" \
      org.opencontainers.image.description="织站 / Loom 后端（Spring Boot 3 + MySQL + claude/dsh harness）"

# git：站点版本历史（SiteVersionService 直接起 git 子进程，见 loom-site）。
#      没装 git 不致命 —— 时间线会一直为空 —— 但这是核心功能，必须装。
# curl：给下面的 HEALTHCHECK 用（temurin 基础镜像里没有）。
# ca-certificates：调上游模型 API（api-direct 引擎和两个 harness 都要走 HTTPS）靠它。
# tzdata：OS 侧的时区数据（JVM 自己也有 tzdb，这里是为了 logs/date 也正确）。
# ripgrep（二进制叫 rg）：★ claude-code 的 Glob / Grep 两个工具是**在内部 spawn `rg`** 实现的
#      （不是自己遍历目录）。缺了 rg，这两个工具一调就是 `EPERM uv_spawn 'rg'` ——
#      而我们的工具白名单是 Read,Write,Edit,Glob,Grep，等于五个里有两个一直不可用：
#      harness 只能靠猜文件名，用户看到的就是"目录内没找到图片""当前目录为空？"。
#      Ubuntu 24.04 官方仓库里有这个包（包名 ripgrep，落在 **universe**，官方 ubuntu 基础镜像
#      默认就启用了该组件；可执行文件是 /usr/bin/rg），不需要额外的 apt 源。
#      万一哪个基础镜像把 universe 关了，`apt-get install` 会当场报 "Unable to locate package"，
#      构建直接失败 —— 不留一个"装了但没装成"的镜像；下面的 `rg --version` 是第二道验证。
RUN apt-get update \
 && apt-get install -y --no-install-recommends git curl ca-certificates tzdata ripgrep \
 && rm -rf /var/lib/apt/lists/*

# ─────────────────────────────────────────── Node 运行时（真 harness 的前提）
#
# 为什么不用 `apt-get install nodejs npm`：Ubuntu 24.04 自带的是 Node 18.19，
#   而 @anthropic-ai/claude-code 的 package.json 写的是 `engines: {node: ">=22.0.0"}`
#   （本机实测 2.1.201 就是这个值），dsh 也要现代 Node —— 18 直接不够用。
#   而且 apt 装的 node 散在 /usr/lib/node_modules + /usr/bin 里，和 npm -g 的
#   prefix 布局对不上。
#
# 为什么是"整块 COPY"而不是下载 tarball：node:22-bookworm-slim 的 /usr/local 布局
#   就是 npm 认的那个 prefix（/usr/local/bin/node + /usr/local/lib/node_modules），
#   拷过来 `npm i -g` 与 `#!/usr/bin/env node` 的 shebang 都能直接用。
#
# ★ 只写死主版本 22（= LTS），补丁号跟着基础镜像 tag 走；**不选 trixie**：那是 Debian 13
#   （glibc 2.41），比 noble 的 2.39 还新，就成了"拿新的跑旧的"——不行。
COPY --from=node:22-bookworm-slim /usr/local/bin/node /usr/local/bin/node
COPY --from=node:22-bookworm-slim /usr/local/lib/node_modules /usr/local/lib/node_modules

# npm/npx 的可执行入口：node 官方镜像里它们是 /usr/local/bin/npm → ../lib/node_modules/npm/bin/npm-cli.js
# 的软链，而上面的 COPY 只拷了 node 和 lib/node_modules 两个路径，软链没跟过来。
# 自己补上（npm-cli.js 带 `#!/usr/bin/env node`，靠刚拷进来的 node 执行）。
# corepack 用不到，顺手删掉（少几 MB，也少一个版本分裂的口子）。
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
 && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
 && rm -rf /usr/local/lib/node_modules/corepack /usr/local/bin/corepack \
 && node --version && npm --version

# ─────────────────────────────────── 两个真 harness：claude-code 与 dsh
#
# ★ 版本钉死，不用 latest：
#   - 这两个包**直接决定 harness 的行为与命令行参数**（--permission-mode 的语义、
#     stream-json 的事件名都在变），浮动版本等于让生产行为随时漂移；
#   - 钉的值就是本机实测过的值（claude-code 2.1.201 / dsh 0.1.2-rc.1），
#     平台侧的 engines.command 与 HarnessOutputParser 都是对着它验的；
#   - 要升级就改这两个 ARG + 重新 build，是一次可 review 的变更，而不是某天重启就变了。
#     dsh 现在是 rc 版：钉住 rc 比钉 latest 稳，升级时请照 DEPLOY.md §10.5 重跑一遍自检。
#
# ★ 体积（实测+估算，DEPLOY.md §10.5 有一张表）：
#   claude-code 的 npm 包只是一个外壳 + 平台原生二进制（linux-x64 约 235 MB）；
#   它的 postinstall（install.cjs）先试 **硬链接**、失败才复制，所以在同一个文件系统里
#   只有一份实体（本机 NTFS 上验证过：bin/claude.exe 与平台包里的是同一个 inode）。
#   dsh 是纯 JS，24945 个文件、约 222 MB。两者合计让镜像大约 **+0.5–0.6 GB**。
#
# ★ 为什么 npm install 放在 COPY jar **之前**：这一层只跟三个 ARG 有关，改 Java 代码
#   不会让它失效，二次构建省掉几百 MB 的下载；反过来放后面，每次改代码都要重装一遍。
ARG NPM_REGISTRY=https://registry.npmmirror.com
ARG CLAUDE_CODE_VERSION=2.1.201
ARG DSH_VERSION=0.1.2-rc.1

# 装完**当场**验证可执行：`claude --version` / `dsh --version` / `rg --version` 只要有一个
# 跑不起来，构建就失败（缺 glibc、原生包没下下来、软链没建对、apt 漏装 ripgrep，
# 都会在这一步暴露），而不是等服务器上用户点了"发送"才发现引擎不可用。
#
# ★ 为什么 `rg --version` 要单独成一条命令、而不是塞进上面那串 echo：
#   `echo "$(xxx --version)"` 的退出码是 echo 的（永远是 0）—— 命令失败也照样打出空行，
#   构建照样绿。只有把 `rg --version` 写成一条独立命令，`set -e` 才会真的让构建失败。
#   它检查的是**容器内 PATH 上的 rg**：claude 的 Glob / Grep 就是这么找它的。
#
# ★ npm 缓存挂载（--mount=type=cache,target=/root/.npm）
#   这两个包合计约 460 MB（claude-code 里塞了个 ~235 MB 的 linux-x64 原生二进制，
#   dsh 展开后 24945 个文件），2 核机器上光是下载+解包就要 3-8 分钟。
#
#   为什么必须挂缓存而不是靠层缓存：
#     BuildKit 的层缓存只在"这条 RUN 之前的所有层都没变"时命中。而这条 RUN 的上游是
#     COPY --from=node（稳定）——听起来够用，但只要 Dockerfile 里这条 RUN **之前**有任何
#     一处改动（换 Node 版本、加一个 apt 包、调整注释以外的指令），整条链就作废，
#     460 MB 要从头再下一遍。缓存挂载存在构建机的 /var/lib/docker/buildkit 里，
#     **不受层失效影响**，下次最多只是重新解包。
#
#   所以这里不再 `npm cache clean --force`：
#     缓存是挂载进来的临时目录，**不进镜像层**，镜像体积一分不涨；
#     而清掉它等于每次重建都白下 460 MB。
#     （真要清，`docker builder prune` 会连它一起清掉，见 deploy/DEPLOY.md 的运维章节。）
RUN --mount=type=cache,target=/root/.npm \
    set -eu; \
    if [ -n "${NPM_REGISTRY:-}" ]; then \
      REG="--registry=${NPM_REGISTRY}"; \
      echo "[build] npm registry = ${NPM_REGISTRY}"; \
    else \
      REG=""; \
      echo '[build] NPM_REGISTRY 为空 → 使用官方 registry.npmjs.org'; \
    fi; \
    npm install -g --no-audit --no-fund ${REG} \
        "@anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}" \
        "@deepseek-ai/dsh@${DSH_VERSION}"; \
    echo "[build] node    = $(node --version)"; \
    echo "[build] npm     = $(npm --version)"; \
    echo "[build] claude  = $(claude --version)"; \
    echo "[build] dsh     = $(dsh --version)"; \
    echo "[build] rg      = $(rg --version | head -n1)"; \
    rg --version > /dev/null

# 非 root 运行。uid/gid 固定成 1001，方便宿主机排查属主（容器里没有别的 1001 用户）。
# --create-home 会建出 /home/loom 并把属主设成 1001:1001 —— 这一步对 harness 是**硬要求**：
#   claude 一次运行会写 ~/.claude.json、~/.claude/{projects,sessions,backups}；
#   dsh 首次运行会在 ~/.dsh/profiles/ 里搭出 headless profile 并建 node_modules 软链。
# $HOME 不可写时两者都会当场 EPERM 退出，所以下面还要 stat 一遍属主，别只依赖 useradd。
RUN groupadd --system --gid 1001 loom \
 && useradd  --system --uid 1001 --gid loom \
             --home-dir /home/loom --create-home --shell /usr/sbin/nologin loom

# 预建两个 harness 的家目录并确认属主：
#   ① 运行期少一步 mkdir，第一次跑 harness 不用赌权限；
#   ② 万一以后有人把命名卷挂到 /home/loom/.claude 或 ~/.dsh 上，Docker 首次创建卷时
#      会**沿用镜像里该目录的属主**，非 root 的 loom 用户才有写权限（和下面 /data 同理）；
#   ③ 断言写成"错了就让构建失败"，不留一个"看起来能跑"的镜像。
ENV HOME=/home/loom
RUN mkdir -p /home/loom/.claude /home/loom/.dsh \
 && chown -R loom:loom /home/loom \
 && test "$(stat -c '%u:%g' /home/loom)" = "1001:1001" \
 && echo "[build] HOME=/home/loom 属主 $(stat -c '%u:%g' /home/loom) ✓"

WORKDIR /app

# 只把 jar 拷进来：运行镜像里没有源码、没有 maven（有 Node，那是给 harness 用的）
COPY --from=builder /build/loom-boot/target/loom.jar /app/loom.jar

# 数据目录：命名卷挂到这里（见 docker-compose.yml 的 loom-data:/data）。
# 先建好并 chown：Docker 首次创建命名卷时会**沿用镜像里该目录的属主**，
# 于是非 root 的 loom 用户才有写权限（.lock / .secret-key / workspaces / deploy 都写这儿）。
RUN mkdir -p /data && chown -R loom:loom /data

USER loom

# HOME 显式指到 loom 用户的家目录（上面为了建目录已经 ENV 过，这里再写一次是让
# "USER 之后 HOME 是什么"一眼可见）：基础镜像里的 HOME 可能是 /root，
# 非 root 用户去写 /root 会 permission denied，而 claude / dsh 都会往 $HOME 写东西。
ENV HOME=/home/loom
ENV TZ=Asia/Shanghai
ENV LOOM_DATA_DIR=/data

# 4G 机器上的 JVM 参数（可在 compose 里用 JAVA_OPTS 覆盖，改完 restart 即可）：
#   -Xms384m -Xmx768m         堆上限 768M：MySQL 还要占 ~500M，得给系统留出余量
#   -XX:MaxMetaspaceSize=192m 元空间封顶，避免类加载把内存吃穿
#   -XX:+UseSerialGC          2 核小机器用 SerialGC —— 没有 G1 的 region / 记忆集开销，
#                             内存和 CPU 都更省；768M 堆的单次停顿也就几十毫秒，
#                             对短请求 + SSE 完全够用。若哪天堆改到 2G 以上、或确实
#                             观察到长停顿，去掉这个参数（回落到默认的 G1）即可。
#   时区/编码：显式钉住，避免容器 locale 不同导致日志和日期出现偏差。
#   ★ 这些**内存参数这次没动**：变的是"容器要留多少内存" —— 一次 harness 运行峰值约
#     400–420 MB，它是 JVM 的子进程、和 JVM 共用一个 cgroup，所以 docker-compose.yml 里
#     loom 的 memory limit 从 1500m 提到了 2200m（理由和并发建议见 DEPLOY.md §10.5.7）。
ENV JAVA_OPTS="-Xms384m -Xmx768m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

# 只对 compose 内部网络暴露；docker-compose.yml 不把 8080 映射到宿主机
EXPOSE 8080

# 健康检查打免登录接口（SecurityConfig 里 /api/public/** 是 permitAll）。
# 返回 200 且是 JSON；-f 让 4xx/5xx 直接判定失败。
# start-period 90s：冷启动要跑 schema.sql + 建演示账号，2 核机器上 30~60s 是常态。
HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=5 \
    CMD curl -fsS http://127.0.0.1:8080/api/public/config > /dev/null || exit 1

# 用 exec 形式起 sh，再由 sh exec java：这样容器里的 PID 1 就是 java，
# docker stop 的 SIGTERM 能直达 JVM，StoreLock 的文件锁才会正常释放。
# 变量不写进 ENTRYPOINT，是为了让 compose 能用 JAVA_OPTS 覆盖（不动镜像）。
STOPSIGNAL SIGTERM
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/loom.jar"]
