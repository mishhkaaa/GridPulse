# Build the executable jar with the root Maven wrapper before building this image (./mvnw -DskipTests package).
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY target/charging-session-service-*.jar /app/app.jar
USER 10001:10001
EXPOSE 8085
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
