#!/bin/sh
# ---------------------------------------------------------------------------
# 容器入口：可选初始化数据库 → 渲染 Nginx 配置 → 启动 Nginx + Spring Boot
#
# 环境变量：
#   PORT             平台注入的对外端口（Nginx 监听）
#   DB_INIT          是否在启动时执行 sql/ 下的建表脚本，默认 true
#   DB_HOST/DB_PORT/DB_NAME/DB_USERNAME/DB_PASSWORD  MySQL 连接信息（仅初始化用）
#   STORAGE_LOCAL_DIR 本地文件持久化目录，Railway 挂载卷到 /app/data
# ---------------------------------------------------------------------------
set -e

export PORT="${PORT:-80}"

# ------------------------------ 1. 数据库初始化 ------------------------------
if [ "${DB_INIT:-true}" = "true" ]; then
    : "${DB_HOST:?DB_HOST is required for DB_INIT}"
    DB_PORT="${DB_PORT:-3306}"
    DB_NAME="${DB_NAME:?DB_NAME is required for DB_INIT}"
    DB_USERNAME="${DB_USERNAME:?DB_USERNAME is required for DB_INIT}"
    DB_PASSWORD="${DB_PASSWORD:-}"

    echo "[init] 等待 MySQL ${DB_HOST}:${DB_PORT}/${DB_NAME} ..."
    # Aiven / 云 MySQL 通常强制 TLS；本地 MySQL 保持关闭
    MYSQL_SSL="${MYSQL_SSL:-false}"
    MYSQL_SSL_ARGS=""
    [ "$MYSQL_SSL" = "true" ] && MYSQL_SSL_ARGS="--ssl"
    i=0
    until mysql $MYSQL_SSL_ARGS --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USERNAME" \
            --password="$DB_PASSWORD" --database="$DB_NAME" \
            --connect-timeout=5 -e "SELECT 1" >/dev/null 2>&1; do
        i=$((i + 1))
        if [ "$i" -ge 30 ]; then
            echo "[init] MySQL 30 次重试仍不可用，退出启动"
            exit 1
        fi
        sleep 2
    done

    # 显式顺序：被 ALTER 的表必须先由 init_schema.sql 创建
    for file in \
        init_schema.sql \
        class_module.sql \
        paper_parse.sql \
        notify_message.sql \
        agent_module.sql \
        agent_module_v2.sql \
        agent_memory.sql \
        mark_dead_letter.sql; do
        path="/app/sql/${file}"
        [ -f "$path" ] || continue
        echo "[init] applying ${file}"
        # 去掉硬编码的 CREATE DATABASE / USE ai_marking，改为跟随平台提供的库名
        sed -E '/^[[:space:]]*(USE|CREATE[[:space:]]+DATABASE)/Id' "$path" \
            | mysql $MYSQL_SSL_ARGS --host="$DB_HOST" --port="$DB_PORT" --user="$DB_USERNAME" \
                    --password="$DB_PASSWORD" --database="$DB_NAME"
    done
    echo "[init] 数据库初始化完成"
fi

# ------------------------------ 2. 渲染 Nginx ------------------------------
# 只替换 ${PORT}，保留 $host / $http_upgrade / $uri 等 Nginx 内置变量
envsubst '${PORT}' \
    < /etc/nginx/templates/default.conf.template \
    > /etc/nginx/conf.d/default.conf

nginx -t
nginx

# ------------------------------ 3. 启动后端 ------------------------------
# 固定 8080：Nginx 对外监听 PORT，后端只在容器内网暴露
exec java -jar /app/app.jar --server.port=8080
