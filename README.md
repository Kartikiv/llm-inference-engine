# LLM Inference Engine

Adaptive routing and experiment tooling for multi-replica LLM serving.

This repository combines a Java router, replica workers backed by llama.cpp, a React operations UI, and an experiment harness for comparing routing, prefix-cache reuse, and real slot save/restore KV migration under repeatable workloads.

## What is in the repo

- `router/`: Spring Boot router with strategy selection, admission control, hedging, metrics, and experiment APIs
- `replica-sim/`: Spring Boot replica worker that fronts a colocated llama.cpp server
- `frontend/`: React UI for chat, replica inspection, admin controls, and experiments
- `load-tester/`: CLI load generator and batch experiment runner
- `k8s/`: Kubernetes manifests for router, replicas, Kafka, frontend, and metrics server
- `observability/`: Prometheus and Grafana assets
- `scripts/`: offline analysis helpers

## Core capabilities

- multiple routing strategies, including cache-affinity, least-queue, intelligent, `mell`, and `mell-bin-pack`
- llama.cpp slot scheduling, `/slots` polling, and prefix-cache reset
- real MELL-style KV migration using llama.cpp slot save/restore and router-mediated file copy
- repeatable experiment runs with CSV export and UI visualizations
- publication-style experiment figures with per-chart PNG/PDF export
- replica self-registration, health polling, and admin drain/enable actions
- Prometheus metrics and Grafana dashboards

## Architecture

### Request path

1. the frontend or a client sends a request to `llm-router`
2. the router picks a replica using the selected routing strategy
3. the replica adapter forwards the request to its colocated llama.cpp server
4. llama.cpp serves the request using slot prefix caching and reports queue/KV metrics
5. the router and UI surface latency, cache, fairness, and allocation metrics

### Runtime modes

- local Docker Compose: synchronous HTTP path, no Kafka required
- Kubernetes: async Kafka path enabled by manifest defaults

## Quick start

### Prerequisites

- Docker with Compose support
- Docker with enough disk to pull the llama.cpp server image and small Hugging Face GGUF model

### Run locally

1. Copy the environment template:

   ```bash
   cp .env.example .env
   ```

2. The default model is `Qwen/Qwen2.5-0.5B-Instruct-GGUF:Q4_K_M`. Override `LLAMA_MODEL_ID` in `.env` if needed.

3. Start the stack:

   ```bash
   docker compose up --build
   ```

4. Open:

   - UI: `http://localhost:3000`
   - router health: `http://localhost:8080/v1/health`

5. Optional observability profile:

   ```bash
   docker compose --profile observability up --build
   ```

### llama.cpp model settings

The default stack starts one `ghcr.io/ggml-org/llama.cpp:server` process per replica with `LLAMA_MODEL_ID=Qwen/Qwen2.5-0.5B-Instruct-GGUF:Q4_K_M`.

Each llama.cpp server runs with `--parallel`, `--metrics`, and `--slot-save-path /kv-migrations`. The router performs real cross-replica migration by saving a source slot, copying the saved file through replica APIs, and restoring it on the target.

## Experiments

The router exposes built-in experiments through the UI and API.

- open the `Experiments` tab in the frontend
- choose strategies, eviction policies, request counts, and concurrency
- export raw CSV when a run completes

For file-backed prompts, provide `router.experiment.prompt-file` as a Spring property or `ROUTER_EXPERIMENT_PROMPT_FILE` as an environment variable. A sample dataset is provided at `examples/prompts.sample.jsonl`.

## Development

### JVM build

```bash
./mvnw test
./mvnw -q -DskipTests package
```

### Frontend build

```bash
cd frontend
npm ci
npm run build
```

### Useful local endpoints

- router replicas: `GET /v1/replicas`
- router health: `GET /v1/health`
- experiments history: `GET /api/v1/experiments`
- experiment CSV: `GET /api/v1/experiments/{id}/csv`

## Deployment

See `DEPLOYMENT.md` for:

- Docker Compose usage
- Kubernetes deployment with `deploy.sh`
- HPA stress testing with `k8s-stress-test.sh`

## Configuration and secret handling

Tracked files:

- `.env.example`
- `config/deploy.env.example`
- `config/k8s-stress.env.example`
- `observability/prometheus/prometheus.k8s.example.yml`

Ignored local files:

- `.env`
- `config/*.env`
- `models/`
- private keys and certificate files

Do not edit the example files in place with real credentials. Copy them locally and keep the real files untracked.

## Current scope

This project now uses llama.cpp for real slot-level KV migration. It is strongest as an experimentation and systems-evaluation repo for routing, prefix-cache-aware placement, bin packing, and MELL-style save/restore migrations around inference replicas.
