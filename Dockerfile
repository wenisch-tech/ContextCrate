# syntax=docker/dockerfile:1.29
# CI passes the base image pinned to the digest it resolved, so the base.digest label is exact.
ARG BASE_IMAGE=cgr.dev/chainguard/jre:latest

# Directory scaffolding only: cgr.dev/chainguard/jre has no shell or package manager, so the
# volume mount points are pre-created and chowned here, then copied into the minimal final image.
FROM cgr.dev/chainguard/wolfi-base:latest AS scaffold
RUN mkdir -p /app/data/models /models

FROM ${BASE_IMAGE}
WORKDIR /app
ARG BUILD_DATE
ARG BUILD_VERSION=dev
ARG BUILD_REVISION=unknown
ARG BASE_DIGEST

# https://github.com/opencontainers/image-spec/blob/main/annotations.md
# Keep in step with the metadata list in .github/workflows/_docker.yml. Labels are public and
# unverified: no secrets, e-mail addresses or internal names. Origin is proven by the signature.
LABEL org.opencontainers.image.title="ContextCrate" \
      org.opencontainers.image.description="Self-hosted RAG platform: ingest websites and Git repositories, search them with hybrid retrieval and get AI answers with verifiable citations." \
      org.opencontainers.image.url="https://contextcrate.eu" \
      org.opencontainers.image.documentation="https://contextcrate.eu/docs/installation/docker/" \
      org.opencontainers.image.source="https://github.com/wenisch-tech/ContextCrate" \
      org.opencontainers.image.authors="Jean-Fabian Wenisch (https://wenisch.tech)" \
      org.opencontainers.image.vendor="wenisch.tech" \
      org.opencontainers.image.licenses="Elastic-2.0" \
      org.opencontainers.image.version="${BUILD_VERSION}" \
      org.opencontainers.image.revision="${BUILD_REVISION}" \
      org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.base.name="cgr.dev/chainguard/jre:latest" \
      org.opencontainers.image.base.digest="${BASE_DIGEST}" \
      tech.wenisch.image.verify="https://contextcrate.eu/docs/installation/docker/#image-metadata-and-verification"
# UID/GID 65532 is this image's built-in "nonroot" user; no groupadd/useradd needed or possible.
COPY --from=scaffold --chown=65532:65532 /app/data /app/data
COPY --from=scaffold --chown=65532:65532 /models /models
COPY LICENSE.md /app/LICENSE.md
COPY --chown=65532:65532 target/contextcrate-*.jar /app/app.jar
USER 65532:65532
# The user has no writable home; JGit keeps its filesystem timing cache under this directory.
ENV XDG_CONFIG_HOME=/tmp/.config
ENV JAVA_TOOL_OPTIONS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/urandom"
VOLUME ["/app/data", "/models"]
EXPOSE 8080
ENTRYPOINT ["java","--enable-native-access=ALL-UNNAMED","-jar","/app/app.jar"]
