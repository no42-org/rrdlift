# Copyright 2026 Ronny Trommer <ronny@no42.org>
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# The jar is platform independent, so it is built once on the build host's platform, not under emulation.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk-noble@sha256:e1a6ad3d4280bd8c0e501c240b51c85534caf2322a2ae9156fc64ed263f3892f AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -ntp dependency:go-offline
COPY src src
RUN ./mvnw -B -ntp -DskipTests package && cp target/rrdlift-*.jar /rrdlift.jar

FROM eclipse-temurin:25-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
ARG VERSION=dev
LABEL org.opencontainers.image.title="rrdlift" \
      org.opencontainers.image.description="Migrates OpenNMS RRDtool and JRobin history into Prometheus-compatible backends" \
      org.opencontainers.image.source="https://github.com/no42-org/rrdlift" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later" \
      org.opencontainers.image.version="${VERSION}"
# The temurin base image lags Ubuntu security updates; take the fixed packages.
RUN apt-get update \
    && apt-get -y --no-install-recommends upgrade \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /rrdlift.jar /opt/rrdlift/rrdlift.jar
# rrdlift writes its plan, label index and state files to the working directory by default; / is not writable for 1000.
RUN install -d -o 1000 -g 1000 /work
WORKDIR /work
USER 1000:1000
ENTRYPOINT ["java", "-jar", "/opt/rrdlift/rrdlift.jar"]
