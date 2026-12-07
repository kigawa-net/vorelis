FROM node:22-alpine AS build
WORKDIR /app
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/index.html web/tsconfig.json web/vite.config.ts ./
COPY web/src/ ./src/
ARG VITE_API_BASE_URL=""
RUN npm run build

FROM nginxinc/nginx-unprivileged:stable-alpine
ARG VITE_API_BASE_URL=""
ENV VORELIS_API_UPSTREAM=api:8080 \
    VORELIS_WEB_CONNECT_SRC=$VITE_API_BASE_URL \
    VORELIS_GRAFANA_UPSTREAM=grafana:3000 \
    VORELIS_NGINX_RESOLVER=127.0.0.11 \
    NGINX_ENVSUBST_FILTER=^VORELIS_
COPY deploy/docker/web.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist/ /usr/share/nginx/html/
