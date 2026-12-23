# Stage 1: Build executable Spring Boot JAR using Maven + Temurin JDK 21
FROM maven:3.10.2-eclipse-temurin-27-alpine AS build
WORKDIR /workspace

# Copy pom.xml first to leverage Docker layer caching for Maven dependencies
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

# Copy source code and package the application (tests run in CI via mvn -B verify)
COPY src ./src
RUN mvn -B -q package -DskipTests

# Stage 2: Minimal non-root runtime image with Temurin JRE 21
FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

# Create a dedicated non-root user and writable directories for raw feed archives and rotating logs
RUN addgroup -S app && adduser -S app -G app \
    && mkdir -p /app/data/archive /app/logs \
    && chown -R app:app /app

COPY --from=build --chown=app:app /workspace/target/sanctions-screening-*.jar /app/app.jar

USER app
EXPOSE 8080

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0" \
    INGESTION_ARCHIVE_DIR="/app/data/archive"

# Probe liveness so container stays alive before the very first OFAC snapshot is ingested
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD wget -qO- http://localhost:8080/actuator/health/liveness || exit 1

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
