# syntax=docker/dockerfile:1.7

# Stage 1: Build embedded React + TypeScript + Vite 3-Tier Behavioral Control Dashboard SPA (ADR 0007 §6).
FROM node:22-alpine AS frontend-builder

WORKDIR /frontend

COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

COPY frontend/ ./
RUN npm run build

# Stage 2: Build Spring Boot executable JAR and unpack it into standard classpath layout
# so Java 25 Leyden AOT (-XX:AOTCacheOutput) caches application and library classes (ADR 0002 §1).
FROM eclipse-temurin:25-jdk-noble AS builder

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /workspace

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -DskipTests dependency:go-offline

COPY src/ src/
COPY --from=frontend-builder /frontend/dist/ src/main/resources/static/admin/
COPY config/policies.yaml config/policies.yaml
RUN ./mvnw -B -DskipTests package \
    && java -Djarmode=tools -jar target/envoy-*.jar extract --destination /workspace/extracted --force \
    && mv /workspace/extracted/envoy-*.jar /workspace/extracted/envoy.jar

# Stage 2: Minimal Java 25 JRE + ffmpeg runtime with Leyden AOT cache trained against the exact runtime JVM.
FROM eclipse-temurin:25-jre-noble AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 envoy \
    && useradd --system --uid 10001 --gid envoy --home-dir /app --shell /usr/sbin/nologin envoy

WORKDIR /app

COPY --from=builder --chown=envoy:envoy /workspace/extracted/ /app/application/
COPY --chown=envoy:envoy config/policies.yaml /app/config/policies.yaml
RUN mkdir -p /app/data && chown -R envoy:envoy /app

USER envoy

# Train Java 25 Leyden AOT cache (JEP 514 + JEP 519 Compact Object Headers) using the isolated aot-train profile.
RUN java \
        -XX:+UseCompactObjectHeaders \
        --enable-native-access=ALL-UNNAMED \
        -XX:AOTCacheOutput=/app/envoy.aot \
        -Dspring.context.exit=onRefresh \
        -jar /app/application/envoy.jar \
        --spring.profiles.active=aot-train \
    && rm -f /tmp/envoy-aot-train.db /tmp/envoy-aot-train.db-wal /tmp/envoy-aot-train.db-shm

ENV ENVOY_JVM_HEAP="-Xmx384m"
EXPOSE 8770

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8770/actuator/health || exit 1

ENTRYPOINT ["sh", "-c", "exec java -XX:+UseCompactObjectHeaders --enable-native-access=ALL-UNNAMED -XX:AOTCache=/app/envoy.aot ${ENVOY_JVM_HEAP} ${JAVA_OPTS:-} -jar /app/application/envoy.jar \"$@\"", "--"]
