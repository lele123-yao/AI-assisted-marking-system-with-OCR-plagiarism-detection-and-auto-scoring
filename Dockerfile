# syntax=docker/dockerfile:1
# ---------------------------------------------------------------------------
# 单容器部署：Nginx（静态前端 + 反向代理） + Spring Boot（8080）
# 适用平台：Railway / Render / Fly.io / 任意支持 Docker 的平台
# ---------------------------------------------------------------------------

# ---------- 1. 前端构建 ----------
FROM node:20-alpine AS frontend-build
WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# ---------- 2. 后端构建 ----------
FROM maven:3.9-eclipse-temurin-21 AS backend-build
WORKDIR /build
COPY pom.xml ./
COPY src/ src/
RUN mvn -B -DskipTests package

# ---------- 3. 运行镜像 ----------
FROM eclipse-temurin:21-jre-jammy

ENV DEBIAN_FRONTEND=noninteractive \
    TZ=Asia/Shanghai

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        nginx \
        gettext-base \
        default-mysql-client \
        curl \
    && rm -rf /var/lib/apt/lists/* \
    && rm -f /etc/nginx/sites-enabled/default

WORKDIR /app

COPY --from=backend-build /build/target/*.jar /app/app.jar
COPY --from=frontend-build /build/frontend/dist /usr/share/nginx/html
COPY sql/ /app/sql/
COPY deploy/railway/entrypoint.sh /app/entrypoint.sh
COPY deploy/railway/nginx.conf.template /etc/nginx/templates/default.conf.template

RUN chmod +x /app/entrypoint.sh \
    && mkdir -p /app/data/uploads /var/log/nginx

# Railway 会注入 PORT；本地 docker run 未设置时 Nginx 默认 80
ENV PORT=80 \
    STORAGE_LOCAL_DIR=/app/data/uploads \
    DB_INIT=true

EXPOSE 80
ENTRYPOINT ["/app/entrypoint.sh"]
