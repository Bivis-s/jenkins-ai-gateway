# syntax=docker/dockerfile:1
#
# Jenkins AI Gateway image (container rules: AGENTS.md §2 invariant 12). Multi-arch: linux/amd64 and linux/arm64, e.g.
#   docker buildx build --platform linux/amd64,linux/arm64 -t jenkins-ai-gateway .
# The build stage runs on the build host's native platform (the jar is architecture-independent);
# only the SQLite native library is picked per TARGETARCH.
#
# Base images are pinned by their multi-arch index digest (the tag is kept for readability). Refresh procedure
# (decision F9): docker buildx imagetools inspect eclipse-temurin:25-jdk  (and 25-jre), copy the "Digest:" of
# the index into both FROM lines, rebuild, run the tests and the container smoke test.

# ---------------------------------------------------------------------------------------------- build
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk@sha256:884a2f8692cc1e2c7e21f95914adf0ae0eafee9a7eb663a12169cc44468256ec AS build
WORKDIR /src

# Dependency layer: only the build definition and the wrapper.
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN --mount=type=cache,target=/root/.gradle \
    sed -i 's/\r$//' gradlew && chmod +x gradlew && ./gradlew --no-daemon -q dependencies > /dev/null

COPY src ./src
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon -q bootJar -x test && cp build/libs/*.jar /app.jar

# Unpack the Boot jar into the efficient "extracted" layout (application jar + lib/).
RUN java -Djarmode=tools -jar /app.jar extract --destination /app

# sqlite-jdbc normally extracts its native library into java.io.tmpdir and loads it from there. In the
# container /tmp is a noexec tmpfs, so loading from it fails. Instead, extract the library for the target
# architecture at build time into a read-only directory of the image and point org.sqlite.lib.path at it.
ARG TARGETARCH
RUN set -eu; \
    case "${TARGETARCH:-amd64}" in \
      amd64) SQLITE_ARCH=x86_64 ;; \
      arm64) SQLITE_ARCH=aarch64 ;; \
      *) echo "unsupported TARGETARCH ${TARGETARCH}" >&2; exit 1 ;; \
    esac; \
    mkdir -p /native-extract /app/native; \
    cd /native-extract; \
    jar xf /app/lib/sqlite-jdbc-*.jar "org/sqlite/native/Linux/${SQLITE_ARCH}/libsqlitejdbc.so"; \
    cp "org/sqlite/native/Linux/${SQLITE_ARCH}/libsqlitejdbc.so" /app/native/libsqlitejdbc.so; \
    chmod 0444 /app/native/libsqlitejdbc.so

# -------------------------------------------------------------------------------------------- runtime
FROM eclipse-temurin:25-jre@sha256:945247f9d092703e0c6be92243ef3c51640229e23ab34d353c8dcdc73e6cd4e6

RUN groupadd --system --gid 10001 gateway \
    && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin gateway \
    && mkdir -p /data \
    && chown 10001:10001 /data \
    && chmod 0700 /data

# Application files are owned by root and read-only for the runtime user.
COPY --from=build --chown=root:root /app /opt/jenkins-gateway

# The process defaults (127.0.0.1:8090) are for bootRun; in the container it listens on 0.0.0.0:8080 and compose
# publishes that as 127.0.0.1:8090 on the host.
ENV GATEWAY_BIND_ADDRESS=0.0.0.0 \
    GATEWAY_PORT=8080 \
    GATEWAY_DATA_DIR=/data \
    GATEWAY_ALLOWED_HOSTS=127.0.0.1:8090 \
    GATEWAY_PUBLIC_BASE_URL=http://127.0.0.1:8090

# JVM hardening (AGENTS.md §2 invariant 10): no attach API (blocks jcmd/jmap/agents), no heap dumps on OOM (a dump would
# contain decrypted secrets), no perf data file, no debug/JMX ports. Exit on OOM so the container restarts
# locked instead of running in a degraded state.
ENV JGW_JAVA_OPTS="-XX:+DisableAttachMechanism -XX:-HeapDumpOnOutOfMemoryError -XX:+ExitOnOutOfMemoryError \
-XX:-UsePerfData -XX:MaxRAMPercentage=75 -Djava.io.tmpdir=/tmp --enable-native-access=ALL-UNNAMED \
-Dorg.sqlite.lib.path=/opt/jenkins-gateway/native -Dorg.sqlite.lib.name=libsqlitejdbc.so"

USER 10001:10001
WORKDIR /opt/jenkins-gateway
VOLUME ["/data"]
EXPOSE 8080

ENTRYPOINT ["sh", "-c", "exec java $JGW_JAVA_OPTS -jar /opt/jenkins-gateway/app.jar"]
