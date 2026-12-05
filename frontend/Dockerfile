# syntax=docker/dockerfile:1
# =============================================================================
#  织站 / Loom —— 前端「只构建、不托管」的镜像
#
#  目标机上没有 Node，所以 `npm run build`（vue-tsc + vite）必须发生在构建阶段。
#  这个 Dockerfile **故意不写运行阶段**：前端产物不由 Node 托管，而是交给
#  deploy/nginx/Dockerfile 里的 Nginx 镜像。
#
#  为什么部署时用的其实不是这个文件：
#  Docker 不能在两个独立的 Dockerfile 之间 `COPY --from`，compose 也不保证
#  "先建前端镜像、再拿它当 nginx 的基础镜像" 的构建顺序。所以真正部署用的是
#  deploy/nginx/Dockerfile —— 它把下面 ① ~ ③ 原样做一遍，然后直接在同一份
#  Dockerfile 里 `COPY --from=webbuild`。**改构建步骤时两个文件要一起改。**
#
#  这个文件保留下来是为了两件事：
#    ④ 单独产出 dist（CI 里或想拷到宿主机时）
#         docker build -f frontend/Dockerfile -t loom-frontend-build .
#         docker create --name loom-dist loom-frontend-build
#         docker cp loom-dist:/app/dist ./frontend/dist && docker rm loom-dist
#    ⑤ 前端构建排错时只跑这一层，不用连带重建 Nginx 镜像
#
#  构建上下文是**仓库根目录**（不是 frontend/）：
#         docker build -f frontend/Dockerfile .
#  这样根目录的 .dockerignore 才能排除 frontend/node_modules、frontend/dist，
#  构建上下文也只需要一份，两个镜像共用同一套忽略规则。
# =============================================================================

FROM node:22-alpine AS webbuild

WORKDIR /app

# npm 的无关噪音关掉；镜像里不做交互，别刷进度条
ENV npm_config_update_notifier=false \
    npm_config_fund=false \
    npm_config_audit=false

# ① 先只拷清单：源码改动不会击穿 node_modules 这一层缓存
COPY frontend/package.json frontend/package-lock.json ./

# ② 装依赖。
#    优先 `npm ci`（严格按 lockfile 装，可复现）。
#    后面这半截 `|| npm install` 是兜底：万一 package.json 与 lockfile 漂移
#    （新加依赖忘了更新 lock），`npm ci` 会直接报错退出 —— 但这条命令是部署链路，
#    宁可用 install 算出一次新树，也不要让用户在服务器上读到 EUSAGE 抓瞎。
#    playwright-core 是 dependencies 里的一员，但它没有 postinstall、不下载浏览器，
#    所以 alpine 上装得动（只用来在开发期跑端到端脚本，前端运行时用不到它）。
RUN npm ci --no-audit --no-fund || npm install --no-audit --no-fund

# ③ 源码 + 构建。
#    `npm run build` = `vue-tsc --noEmit && vite build`，
#    产物目录由 frontend/vite.config.ts 的 build.outDir 决定：dist/
COPY frontend/ ./
RUN npm run build

# 产物在 /app/dist。没有 CMD/ENTRYPOINT —— 这个镜像只用来取文件。
