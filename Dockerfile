# Copyright 2026 Ronny Trommer <ronny@no42.org>
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# The image ships the jar that make build or make release-build left in target/.
# It is the jar CI tested and releases, and it was built through the Maven mirror, so the image build runs no Maven.
FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb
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
# Exactly one jar must match; a stale jar from an older version fails the build here. make clean removes it.
COPY target/rrdlift-*.jar /opt/rrdlift/rrdlift.jar
# rrdlift writes its plan, label index and state files to the working directory by default; / is not writable for 1000.
RUN install -d -o 1000 -g 1000 /work
WORKDIR /work
USER 1000:1000
ENTRYPOINT ["java", "-jar", "/opt/rrdlift/rrdlift.jar"]
