FROM eclipse-temurin:21-jre-jammy

RUN apt-get update \
    && apt-get install -y --no-install-recommends git ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY target/loom-0.1.0.jar app.jar
RUN mkdir -p /var/lib/loom

ENV LOOM_DATA_DIR=/var/lib/loom \
    LOOM_GIT_EXE=/usr/bin/git \
    SERVER_PORT=8088

EXPOSE 8088
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
