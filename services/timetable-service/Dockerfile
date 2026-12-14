FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 timetable
WORKDIR /app
COPY --from=build /workspace/target/room-reservation-1.0-server.jar /app/service.jar
USER timetable
ENV TZ=Europe/Warsaw
EXPOSE 5556 8081
ENTRYPOINT ["java", "-Duser.timezone=Europe/Warsaw", "-cp", "/app/service.jar", "uni.rooms.Server"]
