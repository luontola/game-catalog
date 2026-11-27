FROM eclipse-temurin:25-jre

RUN apt-get update \
    && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*

# A fixed uid, so that a bind mounted data directory can be owned by it.
# The base image's "ubuntu" user already has uid 1000.
RUN groupadd -r -g 10001 app \
    && useradd -r -u 10001 -g app app

WORKDIR /app

ENV APP_ENV=prod
# The data repository is created next to the imported Baserow export
ENV DATA_REPOSITORY=/app/data
ENV IMPORT_DIRECTORY=/app/data

COPY target/uberjar/game-catalog.jar /app/game-catalog.jar

# Without a volume, each new container starts with a new import
COPY data/export_*.zip /app/data/

RUN chown -R app:app /app

USER app

EXPOSE 8080

CMD ["java", \
     "-XX:MaxRAMPercentage=70", \
     "-XX:+UseCompactObjectHeaders", \
     "-XX:+PrintCommandLineFlags", \
     "-jar", "game-catalog.jar"]
