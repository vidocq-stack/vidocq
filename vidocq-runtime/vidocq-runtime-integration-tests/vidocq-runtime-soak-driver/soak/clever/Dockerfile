# The machine of a soak run on Clever Cloud: it builds the two images of the soak and runs them with run.sh.
FROM docker:cli AS docker
FROM eclipse-temurin:25-jdk
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl git openssl rclone unzip \
    && rm -rf /var/lib/apt/lists/*
COPY --from=docker /usr/local/bin/docker /usr/local/bin/docker
COPY --from=docker /usr/local/libexec/docker/cli-plugins /usr/local/libexec/docker/cli-plugins
COPY task.sh /usr/local/bin/soak-task
CMD ["bash", "/usr/local/bin/soak-task"]
