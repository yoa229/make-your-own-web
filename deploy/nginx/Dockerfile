# syntax=docker/dockerfile:1
# =============================================================================
#  织站 / Loom —— 网页镜像（前端 dist + Nginx），一个镜像两层
#
#  ①  webbuild  node:22-alpine     装依赖、vue-tsc 类型检查、vite build → /app/dist
#  ②  runtime   nginx:1.27-alpine  把 dist 拷进 /usr/share/nginx/html，配好反代
#
#  为什么不"先建一个前端镜像、再拿它当 nginx 的基础镜像"：
#  Docker 不能跨 Dockerfile `COPY --from=<另一个镜像的构建阶段>`，compose 也不会
#  为"镜像 A 依赖镜像 B 的产物"排序构建。所以前端构建原样内联在这里。
#  frontend/Dockerfile 是同一套步骤的「只产 dist」版（CI / 单独排查用），
#  **改构建步骤时两个文件要一起改。**（唯一有意保持不一致的地方是下面那个
#  `ARG NPM_REGISTRY`：只有本文件——也就是部署链路——接了国内 npm 镜像，
#  frontend/Dockerfile 仍走官方 registry；需要的话照这边的写法加同样的 ARG 即可。）
#
#  构建（上下文是仓库根目录）：
#      docker build -f deploy/nginx/Dockerfile -t loom-web:latest .
#      docker compose build nginx
# =============================================================================


#  ------------------------------------------------- ① 前端构建（需要 Node，仅在构建期）
FROM node:22-alpine AS webbuild

# npm 走国内镜像（npmmirror 是 registry.npmjs.org 的完整镜像，包内容一致）。
#   ARG 可覆盖：
#     docker build --build-arg NPM_REGISTRY= -f deploy/nginx/Dockerfile .    ← 空值 = 官方源
#     docker compose build nginx      ← 走 .env 里的 NPM_REGISTRY（见 .env.example）
#   空值时不设 registry，npm 用内建的官方 https://registry.npmjs.org。
ARG NPM_REGISTRY=https://registry.npmmirror.com

WORKDIR /app

ENV npm_config_update_notifier=false \
    npm_config_fund=false \
    npm_config_audit=false

# 先拷清单，利用层缓存：只改源码不会重新装 node_modules
COPY frontend/package.json frontend/package-lock.json ./

# npm ci 严格按 lockfile 装；lockfile 与 package.json 漂移时它会报 EUSAGE 退出，
# 用 npm install 兜底（部署链路上宁可多算一次依赖树，也不要让人卡在这儿）。
# registry 用 `npm config set` 落到 /root/.npmrc：
#   - 这一层是普通镜像层，ARG 一变就重建，不会出现"改了 NPM_REGISTRY 但旧 .npmrc 还在"；
#   - 同时也覆盖 postinstall 之类自己再调 npm 的脚本（它们读的是同一份 .npmrc）。
#   - 兜底那句 `|| npm install` 走同一个 registry，不用重复传参。
# npm config get registry 会把最终生效的地址打进构建日志，方便核对。
RUN set -eu; \
    if [ -n "${NPM_REGISTRY:-}" ]; then \
      npm config set registry "${NPM_REGISTRY}"; \
      echo "[build] npm registry = ${NPM_REGISTRY}"; \
    else \
      npm config delete registry > /dev/null 2>&1 || true; \
      echo '[build] NPM_REGISTRY 为空 → 使用官方 registry.npmjs.org'; \
    fi; \
    echo "[build] 生效的 registry: $(npm config get registry)"; \
    npm ci --no-audit --no-fund || npm install --no-audit --no-fund

COPY frontend/ ./

# `npm run build` = `vue-tsc --noEmit && vite build`，产物在 /app/dist
RUN npm run build


# ------------------------------------------------- ② Nginx（运行期只有它）
FROM nginx:1.27-alpine AS runtime

# 官方镜像自带的示例站点要去掉：我们的 nginx.conf 不 include conf.d，
# 留着它只会在 /docker-entrypoint.d/10-listen-on-ipv6-by-default.sh 里被改来改去，
# 白白制造迷惑（真出问题时容易看错配置）。
RUN rm -f /etc/nginx/conf.d/default.conf \
 && rm -rf /usr/share/nginx/html/*

# 前端静态产物：由上面的 webbuild 阶段产出的 dist 拷进来（镜像里自带 dist，
# 目标机上没有 Node，宿主机也就不会有 frontend/dist 可以挂）。
COPY --from=webbuild /app/dist/ /usr/share/nginx/html/

# 容器版配置。这份文件同时也被 docker-compose.yml 只读挂载进容器 —— 
# 挂载优先级更高，好处是改配置不用重建镜像（改完 docker compose restart nginx）。
# 这里 COPY 一份是为了"不挂载也能单独跑这个镜像"。
COPY deploy/nginx/nginx.docker.conf /etc/nginx/nginx.conf

EXPOSE 80

# busybox wget 足够探活：/ 会命中 try_files 回退到 index.html
HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1/ || exit 1
