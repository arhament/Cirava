#!/usr/bin/env bash
# Builds the backend image from the repository root and pushes it to Artifact Registry,
# tagged with the current commit. Needs: docker, gcloud (authenticated), the project and
# region from terraform.tfvars. Usage: infra/cloud/scripts/build-image.sh <project-id> [region]
set -euo pipefail
PROJECT="$1"; REGION="${2:-europe-west1}"
TAG="$(git rev-parse --short HEAD)"
IMAGE="$REGION-docker.pkg.dev/$PROJECT/cirava/backend:$TAG"
test -z "$(git status --porcelain)" || { echo "commit first: the image tag is the commit" >&2; exit 1; }
gcloud auth configure-docker "$REGION-docker.pkg.dev" --quiet
docker build -f infra/cloud/Dockerfile -t "$IMAGE" .
docker push "$IMAGE"
echo "image_tag = \"$TAG\"   # put this in terraform.tfvars, then terraform apply"
