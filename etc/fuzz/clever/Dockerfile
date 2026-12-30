# The fuzzing of etc/fuzz/run.sh as a Clever Cloud task (README.md): one virtual machine that starts, fuzzes and stops.
# The sources are cloned at run time, so restarting the task fuzzes the current branch without building the image again.
FROM eclipse-temurin:25-jdk
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl git rclone unzip \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --create-home fuzz
COPY task.sh /usr/local/bin/fuzz-task
USER fuzz
WORKDIR /home/fuzz
CMD ["bash", "/usr/local/bin/fuzz-task"]
