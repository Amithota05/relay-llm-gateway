FROM maven:3.9.9-eclipse-temurin-21 AS build

WORKDIR /src

COPY pom.xml .
COPY src src

RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp package

FROM eclipse-temurin:25-jre-jammy

WORKDIR /app

# Install curl for Docker health checks
RUN apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

COPY --from=build /src/target/relay.jar /app/relay.jar

USER 10001:10001

ENTRYPOINT ["java","-XX:MaxRAMPercentage=65","-jar","/app/relay.jar"]