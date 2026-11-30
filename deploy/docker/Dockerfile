# syntax=docker/dockerfile:1.20
ARG APP=api

FROM eclipse-temurin:25-jdk AS gradle
WORKDIR /src
ENV GRADLE_USER_HOME=/opt/gradle
COPY gradlew ./
COPY gradle/wrapper/ gradle/wrapper/
RUN ./gradlew --no-daemon --version
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle/libs.versions.toml gradle/
COPY --parents ./apps/*/build.gradle.kts ./modules/*/build.gradle.kts ./
COPY deploy/docker/resolve-dependencies.gradle /tmp/
ARG APP
RUN --mount=type=cache,target=/opt/gradle,sharing=locked \
    ./gradlew --no-daemon --init-script /tmp/resolve-dependencies.gradle resolveContainerDependencies

FROM gradle AS build
COPY --parents ./apps/*/src/main ./modules/*/src/main ./
RUN --mount=type=cache,target=/opt/gradle,sharing=locked \
    ./gradlew --no-daemon ":apps:${APP}:installDist" \
    && mv "apps/${APP}/build/install/${APP}" /dist \
    && rm "/dist/bin/${APP}.bat" \
    && ln -s "${APP}" /dist/bin/start

FROM eclipse-temurin:25-jre-noble AS runtime
WORKDIR /app
RUN groupadd --gid 10001 vorelis \
    && useradd --uid 10001 --gid 10001 --no-create-home vorelis \
    && install -d -o 10001 -g 10001 /app/spool

FROM runtime AS runtime-bot
USER 10001:10001

FROM runtime AS runtime-api
# Healthcheck は bash の /dev/tcp で接続だけを見る（apt に依存しない = ビルドがネットワークに弱くならない）。
# HTTP の内容確認は compose スモークテストが行う（ADR 0037）。
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080"]

# 静的ビルドの ffmpeg をコピーする。apt（Ubuntu のアーカイブ）に依存すると
# ランナーのネットワーク次第でビルドが落ちるため（2026-11-30 に発生）。
FROM mwader/static-ffmpeg:7.1.1-amd64 AS ffmpeg

FROM runtime AS runtime-worker
COPY --from=ffmpeg /ffmpeg /usr/local/bin/ffmpeg
COPY --from=ffmpeg /ffprobe /usr/local/bin/ffprobe
USER 10001:10001

FROM runtime-${APP} AS final
COPY --from=build /dist/ /app/
ENTRYPOINT ["/app/bin/start"]
