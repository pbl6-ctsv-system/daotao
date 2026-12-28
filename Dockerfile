FROM maven:3.9-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /build
COPY pom.xml ./
COPY src/main ./src/main
RUN --mount=type=cache,target=/root/.m2/repository mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
RUN install -d -m 0700 -o 10001 -g 10001 /state/spool
WORKDIR /app
COPY --from=build /build/target/*.jar /app/service.jar
USER 10001:10001
ENTRYPOINT ["java","-Djava.awt.headless=true","-XX:MaxRAMPercentage=65","-jar","/app/service.jar"]
