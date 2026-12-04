# syntax=docker/dockerfile:1

FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
WORKDIR /app

COPY pom.xml .
RUN mvn -B dependency:go-offline

COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

RUN addgroup -S payroute && adduser -S payroute -G payroute

COPY --from=build /app/target/payroute-*.jar /app/app.jar
RUN chown payroute:payroute /app/app.jar

USER payroute
EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
