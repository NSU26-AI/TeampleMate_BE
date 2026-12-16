FROM eclipse-temurin:21-jdk-jammy AS build

WORKDIR /workspace/spring

COPY spring/gradlew ./gradlew
COPY spring/gradle ./gradle
COPY spring/settings.gradle spring/build.gradle ./
COPY spring/src ./src

RUN chmod +x gradlew && ./gradlew bootJar -x test --no-daemon

FROM eclipse-temurin:21-jre-jammy

WORKDIR /app
COPY --from=build --chown=10001:10001 /workspace/spring/build/libs/*.jar /app/app.jar

USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65.0", "-jar", "/app/app.jar"]
