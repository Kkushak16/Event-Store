FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
# Tests need Docker, so they run in CI and not in this build.
RUN --mount=type=cache,target=/root/.m2 sh ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:21-jre
COPY --from=build /app/target/event-store-*.jar /app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app.jar"]
