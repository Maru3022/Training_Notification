# Runtime-only image. The CI pipeline builds the JAR before this stage.
# Wolfi-based Chainguard JRE avoids the currently unpatched Debian 13 base packages.
FROM cgr.dev/chainguard/jre:openjdk-17

WORKDIR /app
COPY --chown=10001:10001 target/*.jar /app/app.jar

USER 10001:10001
EXPOSE 8086 8081
ENTRYPOINT ["/usr/bin/java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
