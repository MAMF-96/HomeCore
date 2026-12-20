# HomeCore server (M0.3). Build from the repository root:
#   docker build -f server/Dockerfile -t homecore-server .
# or use server/docker-compose.yml.

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN chmod +x ./gradlew && ./gradlew --no-daemon :server:installDist

FROM eclipse-temurin:21-jre
ENV HOMECORE_DATA=/data \
    HOMECORE_HOST=0.0.0.0 \
    HOMECORE_PORT=8123
WORKDIR /app
COPY --from=build /src/server/build/install/server/ /app/
RUN useradd --system --uid 10001 --home-dir /app homecore && mkdir -p /data && chown 10001 /data && chmod 700 /data
USER homecore
VOLUME ["/data"]
EXPOSE 8123
ENTRYPOINT ["/app/bin/server"]
