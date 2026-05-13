# Deployment Guide

This document covers the two supported deployment paths:

1. local Docker Compose for development and demos
2. Kubernetes deployment for multi-node evaluation

The repository no longer tracks host IPs, SSH key paths, or personal aliases. Copy the example config files, fill in your own values locally, and keep the real files untracked.

## Local Docker Compose

### Prerequisites

- Docker with Compose support
- Docker/Kubernetes nodes with enough disk to pull the llama.cpp server image and small Hugging Face GGUF model

### Setup

1. Copy the example environment file:

   ```bash
   cp .env.example .env
   ```

2. The default model is `Qwen/Qwen2.5-0.5B-Instruct-GGUF:Q4_K_M`. Override `LLAMA_MODEL_ID` in `.env` if needed.

3. Start the stack:

   ```bash
   docker compose up --build
   ```

4. Optional observability profile:

   ```bash
   docker compose --profile observability up --build
   ```

### Endpoints

- frontend: `http://localhost:3000`
- router health: `http://localhost:8080/v1/health`
- Prometheus: `http://localhost:9090` when the `observability` profile is enabled
- Grafana: `http://localhost:3001` when the `observability` profile is enabled

### llama.cpp runtime

The local stack starts one `ghcr.io/ggml-org/llama.cpp:server` service per replica and sets:

```bash
LLAMA_MODEL_ID=Qwen/Qwen2.5-0.5B-Instruct-GGUF:Q4_K_M
LLAMA_URL=http://llama-N:8080
LLAMA_NUM_SLOTS=4
```

For real MELL migration, llama.cpp runs with `--slot-save-path /kv-migrations`. The router asks a source replica to save a slot, copies the saved file to the target replica, and asks the target to restore it before forwarding the request.

## Kubernetes

Kubernetes deployment uses:

- `llm-router` deployment
- `llm-replica` StatefulSet with a llama.cpp sidecar per pod
- Kafka for the async routing path
- frontend deployment proxied to the router service

### Setup

1. Copy the deploy template:

   ```bash
   cp config/deploy.env.example config/deploy.env
   ```

2. Edit `config/deploy.env` with your Docker Hub namespace, target host, and SSH key path.

3. Run:

   ```bash
   ./deploy.sh
   ```

The script builds and pushes images, substitutes `DOCKER_USER` in the manifests, copies the manifest set to the remote machine, and applies the router, replica, Kafka, and frontend resources.

## Kubernetes Stress Test

The repository includes a parameterized HPA stress runner for a live cluster.

1. Copy the template:

   ```bash
   cp config/k8s-stress.env.example config/k8s-stress.env
   ```

2. Fill in the SSH host, router URL, and key path.

3. Run:

   ```bash
   ./k8s-stress-test.sh
   ```

Useful overrides:

```bash
./k8s-stress-test.sh --workers=50 --duration=300 --strategy=mell
./k8s-stress-test.sh --router=http://cluster.example.com:31578
```

## Prometheus

- `observability/prometheus/prometheus.yml` is the local Docker Compose scrape config
- `observability/prometheus/prometheus.k8s.example.yml` is a template for cluster-specific targets

Do not commit edited environment files or cluster-specific Prometheus targets. The ignore rules already exclude them.
