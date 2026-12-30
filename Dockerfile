# OCI image metadata (overridable via --build-arg)
ARG APP_VERSION=dev
ARG VCS_REF=unknown

# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

# ---- runtime stage ----
FROM eclipse-temurin:21-jre-alpine
ARG APP_VERSION
ARG VCS_REF
LABEL org.opencontainers.image.title="Superset Importer" \
      org.opencontainers.image.description="Web tool for importing Superset dashboards (with charts and datasets) via the API" \
      org.opencontainers.image.version="${APP_VERSION}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.source="https://github.com/Kekbaber/superset-importer"
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
VOLUME /app/data
EXPOSE 8090
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8090/login.html || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]
