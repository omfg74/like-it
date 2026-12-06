FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/like-it-1.1.0.jar app.jar
ENV DATA_DIR=/app/data
EXPOSE 3000
VOLUME ["/app/data"]
ENTRYPOINT ["java", "-jar", "app.jar"]
