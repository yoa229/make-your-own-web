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
#      runtime  eclipse-temurin:21-jre        →  /app/loom.jar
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
FROM eclipse-temurin:21-jre AS runtime

LABEL org.opencontainers.image.title="loom-backend" \
      org.opencontainers.image.description="织站 / Loom 后端（Spring Boot 3 + MySQL）"

# git：站点版本历史（SiteVersionService 直接起 git 子进程，见 loom-site）。
#      没装 git 不致命 —— 时间线会一直为空 —— 但这是核心功能，必须装。
# curl：给下面的 HEALTHCHECK 用（temurin 基础镜像里没有）。
# ca-certificates：调上游模型 API（api-direct 引擎）走 HTTPS 要靠它。
# tzdata：OS 侧的时区数据（JVM 自己也有 tzdb，这里是为了 logs/date 也正确）。
RUN apt-get update \
 && apt-get install -y --no-install-recommends git curl ca-certificates tzdata \
 && rm -rf /var/lib/apt/lists/*

# 非 root 运行。uid/gid 固定成 1001，方便宿主机排查属主（容器里没有别的 1001 用户）。
RUN groupadd --system --gid 1001 loom \
 && useradd  --system --uid 1001 --gid loom \
             --home-dir /home/loom --create-home --shell /usr/sbin/nologin loom

WORKDIR /app

# 只把 jar 拷进来：运行镜像里没有源码、没有 maven、没有 node
COPY --from=builder /build/loom-boot/target/loom.jar /app/loom.jar

# 数据目录：命名卷挂到这里（见 docker-compose.yml 的 loom-data:/data）。
# 先建好并 chown：Docker 首次创建命名卷时会**沿用镜像里该目录的属主**，
# 于是非 root 的 loom 用户才有写权限（.lock / .secret-key / workspaces / deploy 都写这儿）。
RUN mkdir -p /data && chown -R loom:loom /data

USER loom

# HOME 显式指到 loom 用户的家目录：基础镜像里的 HOME 可能是 /root，
# 非 root 用户去写 /root 会 permission denied（git/临时文件都可能踩到）。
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
