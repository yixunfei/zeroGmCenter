# Each stage uses the upstream multi-platform manifest digest.
ARG NODE_IMAGE=docker.io/library/node:22-bookworm-slim@sha256:e9f565d32859f0cbfb52125eafe8be39390f24dac302dc3cdf566e8ba3ab21ee
ARG MAVEN_IMAGE=docker.io/library/maven:3.9.9-eclipse-temurin-17@sha256:f58d59b6273e785ac0a4477f6e9b5ba1d7731c75b906c0f7b34076f1851318cc
ARG JRE_IMAGE=docker.io/library/eclipse-temurin:17-jre-jammy@sha256:aa6381384f8db99762fa7d0d3c2b5de58874e5f12c96df4c13a1455376ae0ed1

# Build the Vite application with the lockfile for reproducible dependencies.
FROM ${NODE_IMAGE} AS frontend-build
WORKDIR /workspace
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
ARG VITE_API_BASE_URL=/api
ENV VITE_API_BASE_URL=${VITE_API_BASE_URL}
RUN npm run build
RUN mkdir -p /release \
    && npm sbom --sbom-format=cyclonedx > /release/frontend.cdx.json \
    && node scripts/release/frontend-notices.mjs /release/frontend-notices

# Package Spring Boot and embed the frontend in Boot's static resource directory.
FROM ${MAVEN_IMAGE} AS backend-build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
COPY --from=frontend-build /workspace/dist ./src/main/resources/static
RUN --mount=type=cache,id=gmweb-maven,target=/root/.m2/repository,sharing=locked \
    mvn -B -ntp -DskipTests package org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom \
      -DoutputName=backend.cdx -DoutputFormat=json -DincludeProvidedScope=false -DincludeBomSerialNumber=false

# Runtime image contains only the packaged application and a non-root user.
FROM ${JRE_IMAGE} AS runtime
WORKDIR /app
RUN groupadd --system --gid 10001 gmweb \
    && useradd --system --uid 10001 --gid gmweb --home-dir /app --shell /usr/sbin/nologin gmweb \
    && install -d -m 0750 -o gmweb -g gmweb /app/data /app/data/dataset-exports /app/data/object-store
COPY --from=backend-build /workspace/target/gm-web-*.jar /app/app.jar
COPY --from=backend-build /workspace/target/backend.cdx.json /app/release/backend.cdx.json
COPY --from=frontend-build /release/ /app/release/
COPY scripts/release/NOTICE.md /app/release/NOTICE.md
RUN chown gmweb:gmweb /app/app.jar
USER 10001:10001
ARG SOURCE_REVISION=unknown
LABEL org.opencontainers.image.revision=${SOURCE_REVISION}

ENV SERVER_PORT=8080 \
    SPRING_PROFILES_ACTIVE=dev \
    DATA_PLATFORM_EXPORT_DIRECTORY=/app/data/dataset-exports \
    OBJECT_STORE_ROOT=/app/data/object-store \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
  CMD wget --quiet --tries=1 --output-document=- http://127.0.0.1:8080/actuator/health | grep -q '"status":"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
