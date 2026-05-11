#!/usr/bin/env bash
set -euo pipefail

CONFIG_FILE="${K8S_STRESS_CONFIG:-config/k8s-stress.env}"
if [[ -f "$CONFIG_FILE" ]]; then
  # shellcheck disable=SC1090
  source "$CONFIG_FILE"
fi

WORKERS="${WORKERS:-30}"
DURATION="${DURATION:-180}"
STRATEGY="${STRATEGY:-intelligent}"
ROUTER_URL="${ROUTER_URL:-}"
SSH_KEY_PATH="${SSH_KEY_PATH:-$HOME/.ssh/id_rsa}"
K8S_HOST="${K8S_HOST:-}"

for arg in "$@"; do
  case "$arg" in
    --workers=*) WORKERS="${arg#*=}" ;;
    --duration=*) DURATION="${arg#*=}" ;;
    --strategy=*) STRATEGY="${arg#*=}" ;;
    --router=*) ROUTER_URL="${arg#*=}" ;;
    --ssh-host=*) K8S_HOST="${arg#*=}" ;;
    --ssh-key=*) SSH_KEY_PATH="${arg#*=}" ;;
    *)
      echo "Unknown flag: $arg" >&2
      exit 1
      ;;
  esac
done

if [[ -z "$ROUTER_URL" || -z "$K8S_HOST" ]]; then
  echo "Set ROUTER_URL and K8S_HOST, or copy config/k8s-stress.env.example to config/k8s-stress.env."
  exit 1
fi

SSH=(ssh -i "$SSH_KEY_PATH" -o StrictHostKeyChecking=accept-new "$K8S_HOST")
run_on_k8s() {
  "${SSH[@]}" "sudo kubectl $*" 2>/dev/null
}

echo "Checking router at ${ROUTER_URL} ..."
health="$("${SSH[@]}" "curl -s --max-time 5 '${ROUTER_URL}/v1/health'" 2>/dev/null || echo '{}')"
status="$(echo "$health" | python3 -c "import json,sys; print(json.load(sys.stdin).get('status','UNKNOWN'))" 2>/dev/null || echo "UNKNOWN")"
if [[ "$status" != "UP" && "$status" != "WAITING_FOR_REPLICAS" ]]; then
  echo "Router is not reachable at ${ROUTER_URL} (status=${status})."
  exit 1
fi
echo "Router status: ${status}"

echo
echo "Resetting llm-replica to its baseline size"
run_on_k8s "scale statefulset llm-replica --replicas=2" || true

echo
echo "Cluster replica state before load:"
"${SSH[@]}" "curl -s '${ROUTER_URL}/v1/replicas'" 2>/dev/null | python3 -c '
import json,sys
data = json.load(sys.stdin)
print(f"{\"replica\":<20} {\"healthy\":<8} {\"queue\":<6} {\"served\":<8}")
for row in data:
    print(f"{row[\"id\"]:<20} {str(row[\"healthy\"]):<8} {row.get(\"queueDepth\", 0):<6} {row.get(\"totalForwarded\", 0):<8}")
' || true

echo
echo "Uploading remote load worker"
"${SSH[@]}" "cat > /tmp/llm-engine-worker.sh" <<'WORKER'
#!/usr/bin/env bash
set -euo pipefail
router_url="$1"
strategy="$2"
duration="$3"
prompts=(
  "Explain transformer attention and its latency implications during inference."
  "Describe the trade-offs between KV cache reuse and fairness across replicas."
  "How does continuous batching change the cost of prefill and decode phases?"
  "What is the role of hedging in tail-latency reduction for distributed systems?"
  "Explain how prompt locality changes routing quality in multi-replica serving."
  "Describe the practical limits of migrating KV state across inference workers."
)
end=$((SECONDS + duration))
count=0
errors=0
while [[ $SECONDS -lt $end ]]; do
  prompt="${prompts[$((count % ${#prompts[@]}))]}"
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 40 -X POST "${router_url}/v1/generate" \
    -H "Content-Type: application/json" \
    -d "{\"prompt\":\"${prompt}\",\"strategy\":\"${strategy}\",\"maxOutputTokens\":96}" || echo "000")
  [[ "$code" != "200" ]] && errors=$((errors + 1))
  count=$((count + 1))
done
echo "requests=${count} errors=${errors}"
WORKER
"${SSH[@]}" "chmod +x /tmp/llm-engine-worker.sh"

echo
echo "Launching ${WORKERS} workers for ${DURATION}s with strategy=${STRATEGY}"
for worker in $(seq 1 "$WORKERS"); do
  "${SSH[@]}" "/tmp/llm-engine-worker.sh '${ROUTER_URL}' '${STRATEGY}' '${DURATION}' >/tmp/llm-engine-worker-${worker}.log 2>&1 &"
done

echo
printf "%-8s %-10s %-10s %-12s %s\n" "time" "replicas" "cpu%" "status" "note"
printf "%s\n" "---------------------------------------------------------------"
peak_replicas=0
started_at=$SECONDS
for _ in $(seq 1 $(((DURATION + 30) / 10))); do
  sleep 10
  elapsed=$((SECONDS - started_at))
  hpa="$(run_on_k8s "get hpa llm-replica-hpa" || true)"
  replicas="$(echo "$hpa" | awk 'NR==2{print $7}')"
  cpu="$(echo "$hpa" | awk 'NR==2{gsub(/%/,\"\",$3); print $3}')"
  state="$(echo "$hpa" | awk 'NR==2{print $2}')"
  note=""
  if [[ "$replicas" =~ ^[0-9]+$ && "$replicas" -gt "$peak_replicas" ]]; then
    peak_replicas="$replicas"
    note="scaled up"
  fi
  printf "%-8ss %-10s %-10s %-12s %s\n" "$elapsed" "${replicas:-?}" "${cpu:-?}" "${state:-?}" "$note"
done

echo
echo "Cluster replica state after load:"
"${SSH[@]}" "curl -s '${ROUTER_URL}/v1/replicas'" 2>/dev/null | python3 -c '
import json,sys
data = json.load(sys.stdin)
print(f"{\"replica\":<20} {\"queue\":<6} {\"served\":<8} {\"cache_hit_rate\":<14}")
for row in data:
    hits = row.get("cacheHits", 0)
    misses = row.get("cacheMisses", 0)
    denom = hits + misses
    hit_rate = 0 if denom == 0 else (hits / denom) * 100
    print(f"{row['id']:<20} {row.get('queueDepth', 0):<6} {row.get('totalForwarded', 0):<8} {hit_rate:>11.1f}%")
' || true

echo
echo "Peak replica count: ${peak_replicas}"
