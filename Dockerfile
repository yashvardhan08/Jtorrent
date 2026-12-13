# Stage 1: Build executable Spring Boot JAR with JDK 21
FROM maven:3.9-eclipse-temurin-21-alpine AS builder
WORKDIR /workspace

COPY pom.xml ./
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q package -DskipTests

# Stage 2: Minimal non-root JRE 21 runtime image
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S jtorrent && adduser -S jtorrent -G jtorrent \
    && mkdir -p /downloads && chown -R jtorrent:jtorrent /app /downloads

COPY --from=builder /workspace/target/bittorrent-*.jar /app/jtorrent.jar

USER jtorrent
VOLUME ["/downloads"]

# Usage: docker run --rm -v "$(pwd)/downloads:/downloads" -v "$(pwd)/sample.torrent:/torrents/sample.torrent:ro" jtorrent /torrents/sample.torrent /downloads
ENTRYPOINT ["java", "-jar", "/app/jtorrent.jar"]
