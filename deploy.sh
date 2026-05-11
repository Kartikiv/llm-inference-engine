#!/usr/bin/env bash
set -euo pipefail

CONFIG_FILE="${DEPLOY_CONFIG:-config/deploy.env}"
if [[ -f "$CONFIG_FILE" ]]; then
  # shellcheck disable=SC1090
  source "$CONFIG_FILE"
fi

DOCKER_USER="${DOCKER_USER:-${1:-}}"
TARGET_HOST="${TARGET_HOST:-${2:-}}"
SSH_KEY_PATH="${SSH_KEY_PATH:-${3:-$HOME/.ssh/id_rsa}}"
SSH_USER="${SSH_USER:-ubuntu}"
REMOTE_K8S_DIR="${REMOTE_K8S_DIR:-llm-inference-engine-k8s}"

if [[ -z "$DOCKER_USER" || -z "$TARGET_HOST" ]]; then
  echo "Usage: DOCKER_USER=<dockerhub-user> TARGET_HOST=<host-or-ip> ./deploy.sh"
  echo "Or copy config/deploy.env.example to config/deploy.env and edit it."
  exit 1
fi

SSH_TARGET="${SSH_USER}@${TARGET_HOST}"
SSH=(ssh -i "$SSH_KEY_PATH" -o StrictHostKeyChecking=accept-new "$SSH_TARGET")
SCP=(scp -i "$SSH_KEY_PATH" -o StrictHostKeyChecking=accept-new)

echo "==> Building JVM artifacts"
./mvnw -q -DskipTests package

echo "==> Building and pushing container images"
docker buildx build --platform linux/amd64 --tag "${DOCKER_USER}/llm-router:latest" --file Dockerfile.router --push .
docker buildx build --platform linux/amd64 --tag "${DOCKER_USER}/llm-replica:latest" --file Dockerfile.replica --push .
docker buildx build --platform linux/amd64 --tag "${DOCKER_USER}/llm-llama-server:latest" --file Dockerfile.llama-server --push .
docker buildx build --platform linux/amd64 --tag "${DOCKER_USER}/llm-frontend:latest" --file frontend/Dockerfile --push frontend/

echo "==> Preparing manifests"
tmpdir="$(mktemp -d)"
trap 'rm -rf "$tmpdir"' EXIT
cp -r k8s "$tmpdir/"
sed -i.bak "s|DOCKER_USER|${DOCKER_USER}|g" \
  "$tmpdir/k8s/router-deployment.yaml" \
  "$tmpdir/k8s/replica-statefulset.yaml" \
  "$tmpdir/k8s/frontend-deployment.yaml"
find "$tmpdir/k8s" -name '*.bak' -delete

echo "==> Copying manifests to ${SSH_TARGET}"
"${SSH[@]}" "mkdir -p ~/${REMOTE_K8S_DIR}"
"${SCP[@]}" -r "$tmpdir/k8s" "${SSH_TARGET}:~/${REMOTE_K8S_DIR}/"

echo "==> Applying manifests"
"${SSH[@]}" bash <<REMOTE
set -euo pipefail
sudo kubectl apply -f ~/${REMOTE_K8S_DIR}/k8s/metrics-server.yaml
sudo kubectl apply -f ~/${REMOTE_K8S_DIR}/k8s/kafka-statefulset.yaml
sudo kubectl wait --for=condition=ready pod/kafka-0 --timeout=180s
sudo kubectl apply -f ~/${REMOTE_K8S_DIR}/k8s/router-deployment.yaml
sudo kubectl apply -f ~/${REMOTE_K8S_DIR}/k8s/replica-statefulset.yaml
sudo kubectl apply -f ~/${REMOTE_K8S_DIR}/k8s/frontend-deployment.yaml
sudo kubectl rollout restart deployment/llm-router || true
sudo kubectl rollout restart deployment/llm-frontend || true
sudo kubectl rollout restart statefulset/llm-replica || true
sudo kubectl rollout status deployment/llm-router --timeout=180s
sudo kubectl rollout status deployment/llm-frontend --timeout=180s
sudo kubectl rollout status statefulset/llm-replica --timeout=420s
REMOTE

router_port="$("${SSH[@]}" "sudo kubectl get svc llm-router -o jsonpath='{.spec.ports[0].nodePort}'" 2>/dev/null || echo 31578)"
frontend_port="$("${SSH[@]}" "sudo kubectl get svc llm-frontend-service -o jsonpath='{.spec.ports[0].nodePort}'" 2>/dev/null || echo 30300)"

cat <<EOF

Deployment complete.

Frontend: http://${TARGET_HOST}:${frontend_port}
Router:   http://${TARGET_HOST}:${router_port}/v1/health

Quick check:
curl -X POST http://${TARGET_HOST}:${router_port}/v1/generate/stream \
  -H 'Content-Type: application/json' \
  -d '{"prompt":"Explain adaptive routing for LLM inference.","maxOutputTokens":64,"strategy":"intelligent"}'
EOF
