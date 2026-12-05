# ---- build
# The build output is plain JVM bytecode, so compile on the builder's own platform
# (fast) even when the image targets another one, such as arm64.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
# Download Gradle and dependencies in their own layer, so code changes rebuild fast.
RUN ./gradlew --no-daemon -q dependencies > /dev/null
COPY src ./src
RUN ./gradlew --no-daemon -q installDist -x test

# ---- runtime
FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends fontconfig fonts-dejavu-core curl \
    && rm -rf /var/lib/apt/lists/* \
    && (getent passwd 1000 > /dev/null || useradd --system --uid 1000 --home /data pdsl) \
    && mkdir -p /data /import && chown 1000:1000 /data
COPY --from=build /src/build/install/pdsl-server /opt/pdsl
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
ENV LANG=C.UTF-8 \
    PDSL_PORT=8080 \
    PDSL_DATA_DIR=/data \
    PDSL_IMPORT_DIR=/import \
    JAVA_OPTS="-Djava.awt.headless=true -XX:MaxRAMPercentage=75"
EXPOSE 8080
VOLUME ["/data"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s CMD curl -fsS http://localhost:8080/.well-known/pdsl > /dev/null || exit 1
ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
