FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /build/target/member-service-0.1.0.jar /app/service.jar
COPY config.yml /app/config.yml
EXPOSE 8080 8081
CMD ["sh", "-c", "java -Ddw.server.applicationConnectors[0].port=${PORT:-8080} -jar /app/service.jar server /app/config.yml"]
