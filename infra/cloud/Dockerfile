# The Cirava backend image (docs/adr/0036). Built from the repository root:
#   docker build -f infra/cloud/Dockerfile -t cirava-backend .
# Stage 1 compiles :shared and :backend without the Android module or SDK; stage 2 is a
# JRE with a non-root user and nothing else. No secret, address or configuration is baked
# in: everything comes from the environment at run time (BackendConfig), and a hosted
# profile refuses to start on a development default.
FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /src
ENV CIRAVA_BACKEND_ONLY=true GRADLE_OPTS="-Dorg.gradle.daemon=false"
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY shared ./shared
COPY backend ./backend
RUN chmod +x gradlew && ./gradlew --no-daemon --console=plain :backend:installDist

FROM eclipse-temurin:17-jre-jammy
RUN groupadd --system cirava && useradd --system --gid cirava --no-create-home cirava
WORKDIR /app
COPY --from=build /src/backend/build/install/backend/ /app/
# Readable by the unprivileged user it runs as. Found rehearsing infra/selfhost (2026-11-01): 135 of the
# copied jars arrived owner-only (-rw-------), so the JVM, running as "cirava", could not read Ktor's
# core and stopped with NoClassDefFoundError before serving anything. Nothing here is writable by it.
RUN chmod -R a+rX /app
USER cirava
ENV PORT=8080
EXPOSE 8080
# `backend` serves; `backend migrate` applies migrations and exits (the Cloud Run job).
ENTRYPOINT ["/app/bin/backend"]
