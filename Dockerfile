# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

# ---- runtime stage ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -g 1000 -S app \
    && adduser -u 1000 -S -G app app \
    && mkdir -p /app/data \
    && chown -R app:app /app
COPY --from=build --chown=app:app /app/target/*.jar app.jar
VOLUME /app/data
USER app
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "app.jar"]
