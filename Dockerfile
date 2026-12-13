# Server image: docker build -t rooms-server .   (normally started through docker-compose.yml)
# ---- build stage: compiles the project and makes target/*-server.jar
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -Dmaven.test.skip=true package

# ---- run stage: only a JRE and the server jar
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 rooms
WORKDIR /app
COPY --from=build /app/target/room-reservation-*-server.jar /app/server.jar
USER rooms
EXPOSE 5555
# DB_URL, DB_USER, DB_PASS come from docker-compose.yml; TZ matters because the server compares bookings with "now"
ENV TZ=Europe/Warsaw
ENTRYPOINT ["sh", "-c", "exec java -Duser.timezone=${TZ} -jar /app/server.jar"]
