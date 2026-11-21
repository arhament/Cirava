# The backend image from an already-built install (2026-11-22), for machines too small to compile it
# (Oracle's Always Free AMD micro has 1 GB). The same runtime and user as infra/cloud/Dockerfile; ./app is
# copied in at deploy time from an image built elsewhere and is git-ignored.
FROM eclipse-temurin:17-jre-jammy
RUN groupadd --system cirava && useradd --system --gid cirava --no-create-home cirava
WORKDIR /app
COPY app/ /app/
RUN chmod -R a+rX /app
USER cirava
ENV PORT=8080
EXPOSE 8080
ENTRYPOINT ["/app/bin/backend"]
