FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml ./
COPY backend/src ./backend/src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system tiet && useradd --system --gid tiet tiet \
    && install -d -o tiet -g tiet /app/uploads

ENV NODE_ENV=production
ENV PORT=5050
COPY --from=builder /app/target/tiet-sync-1.0.0.jar /app/tiet-sync.jar
COPY server/src/views ./server/src/views
COPY server/public ./server/public
COPY public ./public
COPY openapi.json ./openapi.json

USER tiet
EXPOSE 5050
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD curl -fsS http://localhost:${PORT}/api/ready || exit 1
ENTRYPOINT ["java", "-jar", "/app/tiet-sync.jar"]
