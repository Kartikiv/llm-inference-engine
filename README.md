# LLM Inference Engine

Adaptive routing and experiment tooling for multi-replica LLM serving.

This repository combines a Java router, replica workers backed by vLLM, a React operations UI, and an experiment harness for comparing routing, prefix-cache reuse, and MELL-style migration decisions under repeatable workloads.

## What is in the repo

- `router/`: Spring Boot router with strategy selection, admission control, hedging, metrics, and experiment APIs
- `replica-sim/`: Spring Boot replica worker that fronts a colocated vLLM OpenAI-compatible server
- `frontend/`: React UI for chat, replica inspection, admin controls, and experiments
- `load-tester/`: CLI load generator and batch experiment runner
- `k8s/`: Kubernetes manifests for router, replicas, Kafka, frontend, and metrics server
- `observability/`: Prometheus and Grafana assets
- `scripts/`: offline analysis helpers

## Core capabilities

- multiple routing strategies, including cache-affinity, least-queue, intelligent, `mell`, and `mell-bin-pack`
- vLLM OpenAI-compatible completions, `/metrics` polling, and prefix-cache reset
- MELL migration accounting gated on real vLLM KV-transfer capability metadata
- repeatable experiment runs with CSV export and UI visualizations
- publication-style experiment figures with per-chart PNG/PDF export
- replica self-registration, health polling, and admin drain/enable actions
- Prometheus metrics and Grafana dashboards

## Architecture

### Request path

1. the frontend or a client sends a request to `llm-router`
2. the router picks a replica using the selected routing strategy
3. the replica adapter forwards the request to its colocated vLLM server
4. vLLM serves the request using prefix caching and reports queue/KV metrics
5. the router and UI surface latency, cache, fairness, and allocation metrics

### Runtime modes

- local Docker Compose: synchronous HTTP path, no Kafka required
- Kubernetes: async Kafka path enabled by manifest defaults

## Quick start

### Prerequisites

- Docker with Compose support
- Docker with enough disk to pull the vLLM CPU image and small Hugging Face model

### Run locally

1. Copy the environment template:

   ```bash
   cp .env.example .env
   ```

2. The default model is `Qwen/Qwen2.5-0.5B-Instruct`. Override `VLLM_MODEL_ID` in `.env` if needed.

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

### vLLM model settings

The default stack starts one `vllm/vllm-openai-cpu` process per replica with `VLLM_MODEL_ID=Qwen/Qwen2.5-0.5B-Instruct`.

Set `VLLM_KV_TRANSFER_ENABLED=true` only when the vLLM endpoint is a real KV-transfer-capable deployment, such as a disaggregated prefill setup with a supported connector. Plain vLLM prefix caching is not cross-replica KV migration.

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

This project is now vLLM-only. It is strongest as an experimentation and systems-evaluation repo for routing, prefix-cache-aware placement, and MELL-style migration decisions around inference replicas. MELL migrations are only counted when a replica advertises `kvTransferEnabled=true`, which should only be enabled for a real vLLM KV-transfer-capable deployment.
