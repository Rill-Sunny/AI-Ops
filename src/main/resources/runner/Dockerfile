ARG RUNTIME_IMAGE=eclipse-temurin:23.0.2_7-jre-noble@sha256:482448f7d10c123f7453a2ef54035a315399547fdfc8339c37b69995845b8738
FROM ${RUNTIME_IMAGE}
WORKDIR /app
COPY app.jar /app/app.jar
COPY las-operations.txt /runner/runner/las-operations.txt
COPY ContainerHttpProbe.class /runner/com/agentops/aiopsagent/runner/ContainerHttpProbe.class
USER 10001:10001
ENV SPRING_PROFILES_ACTIVE=docker
ENTRYPOINT ["java", "-Dloader.main=com.limitactivitysystem.deployment.ContainerEntrypoint", "-cp", "/app/app.jar", "org.springframework.boot.loader.launch.PropertiesLauncher"]
CMD ["run"]
ARG TASK_ID
ARG ATTEMPT_ID
ARG SOURCE_SHA
# A single final instruction keeps ownership labels off intermediate build-cache images.
LABEL aiops.task="${TASK_ID}" aiops.attempt="${ATTEMPT_ID}" org.opencontainers.image.revision="${SOURCE_SHA}"
