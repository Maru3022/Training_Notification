# Runtime-only image. The CI pipeline builds the JAR before this stage.
# Ubuntu 22.04 carries vendor-patched expat and util-linux packages that are
# not yet fixed in Debian 13 stable; the exact resulting image is scanned in CI.
FROM eclipse-temurin:17-jre-jammy

RUN apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin app \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --chown=10001:10001 target/*.jar /app/app.jar

USER 10001:10001
EXPOSE 8086 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
