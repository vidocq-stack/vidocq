#
# Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
#
# This program and the accompanying materials are made available under the
# terms of the Eclipse Public License 2.0 which is available at
# https://www.eclipse.org/legal/epl-2.0/
#
# This Source Code may also be made available under the following Secondary
# Licenses when the conditions for such availability set forth in the Eclipse
# Public License, v. 2.0 are satisfied: GNU General Public License, version 2
# or any later version, which is available at
# https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
#
# It is also made available under the European Union Public Licence v. 1.2,
# which is available at
# https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
#
# SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
#

# syntax=docker/dockerfile:1.7
#
# Image dédiée aux benchmarks Chappe, exécutée sur Docker distant via
# `docker --context macuntu` pour s'isoler du bruit de la machine dev.
#
# Stage 1 : build Maven + JDK 25
# Stage 2 : run JDK 25 minimal avec classes + dépendances copiées

ARG JDK_TAG=25-jdk-noble

FROM eclipse-temurin:${JDK_TAG} AS build
WORKDIR /chappe

# The repository's Maven wrapper (the version pinned in .mvn/wrapper, as on CI) and
# the snapshot repository of vidocq-parent (CHAPPE-042).
COPY mvnw ./
COPY .mvn .mvn
COPY chappe-bench/docker/maven-settings.xml .bench-settings.xml

# Only the POMs first, for the cache of the dependency resolution: the reactor needs the POM of every module it lists,
# the ones the bench does not build included (chappe-websocket, chappe-grpc, chappe-files, chappe-grpc-client,
# chappe-test-support, ...), or Maven stops on a module whose folder is missing.
COPY pom.xml ./
COPY chappe-api/pom.xml                               chappe-api/pom.xml
COPY chappe-http/pom.xml                              chappe-http/pom.xml
COPY chappe-test-support/pom.xml                      chappe-test-support/pom.xml
COPY chappe-core/pom.xml                              chappe-core/pom.xml
COPY chappe-websocket/pom.xml                         chappe-websocket/pom.xml
COPY chappe-grpc/pom.xml                              chappe-grpc/pom.xml
COPY chappe-files/pom.xml                             chappe-files/pom.xml
COPY chappe-grpc-client/pom.xml                       chappe-grpc-client/pom.xml
COPY chappe-tests/pom.xml                             chappe-tests/pom.xml
COPY chappe-bench/pom.xml                             chappe-bench/pom.xml
COPY chappe-conformance/pom.xml                       chappe-conformance/pom.xml
COPY chappe-examples/pom.xml                          chappe-examples/pom.xml
COPY chappe-cli/pom.xml                               chappe-cli/pom.xml
COPY chappe-static-index-maven-plugin/pom.xml         chappe-static-index-maven-plugin/pom.xml

RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -s .bench-settings.xml -pl chappe-bench -am -DskipTests dependency:go-offline -B || true

# The sources of what chappe-bench builds with -am: chappe-core, chappe-http and chappe-api. The tests of chappe-http
# compile the HTTP/2 fixtures of chappe-test-support as test sources (build-helper in its POM), even with -DskipTests.
COPY chappe-api/src                                   chappe-api/src
COPY chappe-http/src                                  chappe-http/src
COPY chappe-core/src                                  chappe-core/src
COPY chappe-bench/src                                 chappe-bench/src
COPY chappe-test-support/src                              chappe-test-support/src

# Build + copie des dépendances à côté du jar
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -s .bench-settings.xml -pl chappe-bench -am -DskipTests package \
    && ./mvnw -s .bench-settings.xml -pl chappe-bench -DskipTests -DincludeScope=runtime \
         dependency:copy-dependencies \
         -DoutputDirectory=/chappe/chappe-bench/target/dependency


FROM eclipse-temurin:${JDK_TAG} AS run
WORKDIR /chappe

COPY --from=build /chappe/chappe-bench/target/classes     /chappe/classes
COPY --from=build /chappe/chappe-bench/target/dependency  /chappe/deps

# Entrypoint par défaut : micro-benchs JMH (OptimizationsRunner).
# Override via `docker run ... <class>` pour lancer p. ex. ServerComparison.
ENV CHAPPE_MAIN=io.vidocq.transport.chappe.bench.OptimizationsRunner

ENTRYPOINT ["sh", "-c", "java --enable-preview -cp \"/chappe/classes:/chappe/deps/*\" ${1:-$CHAPPE_MAIN}", "--"]
