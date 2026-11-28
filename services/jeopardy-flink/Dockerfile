FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

FROM flink:1.20.1-java17
COPY --from=build --chown=flink:flink /app/target/jeopardy-flink-*.jar /opt/flink/usrlib/jeopardy-flink.jar
USER flink
