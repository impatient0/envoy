#!/usr/bin/env bash
# Starts a disposable local preview of Envoy's Admin Dashboard:
#   1. Packages the Spring Boot JAR (skipped if already built and --rebuild is not passed)
#   2. Boots Envoy on 127.0.0.1:8770 against a fresh temp SQLite DB with ENVOY_ADMIN_TOKEN=preview-token
#   3. Seeds realistic contacts, policy overrides, 1 quarantined override, and 24h telemetry
#   4. Launches Vite dev server on http://127.0.0.1:5173/admin/ and cleans up on Ctrl+C

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENVOY_PORT="${ENVOY_PREVIEW_PORT:-8770}"
VITE_PORT="${VITE_PREVIEW_PORT:-5173}"
ADMIN_TOKEN="${ENVOY_ADMIN_TOKEN:-preview-token}"
DB_PATH="${ENVOY_PREVIEW_DB:-/tmp/envoy-ui-preview.db}"
REBUILD=false

if [[ "${1:-}" == "--rebuild" ]]; then
  REBUILD=true
fi

JAR_PATH="$(find "${REPO_ROOT}/target" -maxdepth 1 -name 'envoy-*.jar' ! -name '*.original' 2>/dev/null | head -n 1 || true)"
if [[ -z "${JAR_PATH}" || "${REBUILD}" == "true" ]]; then
  echo "[preview] Packaging Envoy JAR..."
  (cd "${REPO_ROOT}" && ./mvnw -B -DskipTests package)
  JAR_PATH="$(find "${REPO_ROOT}/target" -maxdepth 1 -name 'envoy-*.jar' ! -name '*.original' | head -n 1)"
fi

rm -f "${DB_PATH}" "${DB_PATH}-wal" "${DB_PATH}-shm"

ENVOY_PID=""
cleanup() {
  if [[ -n "${ENVOY_PID}" ]] && kill -0 "${ENVOY_PID}" 2>/dev/null; then
    echo ""
    echo "[preview] Stopping Envoy backend (PID ${ENVOY_PID})..."
    kill "${ENVOY_PID}" 2>/dev/null || true
    wait "${ENVOY_PID}" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

echo "[preview] Starting Envoy backend on 127.0.0.1:${ENVOY_PORT} (DB: ${DB_PATH})..."
java --enable-native-access=ALL-UNNAMED -jar "${JAR_PATH}" \
  --spring.datasource.url="jdbc:sqlite:${DB_PATH}" \
  --envoy.policy.config-path="${REPO_ROOT}/config/policies.yaml" \
  --envoy.admin.token="${ADMIN_TOKEN}" \
  --envoy.admin.cookie-secure=false \
  --envoy.scheduler.enabled=false \
  --envoy.missions.deadline-sweep-enabled=false \
  --envoy.honcho.enabled=false \
  --server.address=127.0.0.1 \
  --server.port="${ENVOY_PORT}" >/tmp/envoy-ui-preview.log 2>&1 &
ENVOY_PID=$!

for _ in $(seq 1 40); do
  if curl -fsS "http://127.0.0.1:${ENVOY_PORT}/actuator/health" >/dev/null 2>&1; then
    break
  fi
  sleep 0.25
done

if ! curl -fsS "http://127.0.0.1:${ENVOY_PORT}/actuator/health" >/dev/null 2>&1; then
  echo "[preview] Envoy failed to start. Last log lines:" >&2
  tail -n 40 /tmp/envoy-ui-preview.log >&2
  exit 1
fi

echo "[preview] Seeding sample contacts, overrides, quarantine warning, and 24h telemetry..."
python3 - "${DB_PATH}" <<'PYEOF'
import datetime, json, sqlite3, sys

db_path = sys.argv[1]
now = datetime.datetime.now(datetime.timezone.utc)
iso = lambda dt: dt.strftime("%Y-%m-%dT%H:%M:%SZ")
t0, t1, t2 = iso(now), iso(now - datetime.timedelta(hours=2)), iso(now - datetime.timedelta(hours=5))

con = sqlite3.connect(db_path)
cur = con.cursor()
cur.executemany(
    """INSERT OR REPLACE INTO chat_settings
       (chat_id, tags_json, external_peer_id, autonomy_paused, autonomy_paused_reason, paused_at, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (100042, json.dumps(["friend", "vip"]), "alex_k", 0, None, None, t2, t1),
        (100108, json.dumps(["colleague"]), "maria_s", 1, "Stepping in personally on Q4 roadmap", t1, t2, t1),
        (100255, json.dumps(["client"]), None, 0, None, None, t2, t2),
        (100399, json.dumps(["friend", "shadow"]), None, 0, None, None, t2, t2),
    ],
)
cur.executemany(
    """INSERT OR REPLACE INTO policy_overrides
       (scope_type, scope_key, field_path, value_json, updated_at, updated_by)
       VALUES (?, ?, ?, ?, ?, ?)""",
    [
        ("defaults", "global", "focus.half_life", json.dumps("180s"), t1, "admin"),
        ("primary_profile", "friend", "reasoning_effort", json.dumps("medium"), t1, "admin"),
        ("chat", "100042", "pickup_curve.availability_windows", json.dumps(["09:00-23:59"]), t1, "mcp"),
        ("chat", "100042", "instructions", json.dumps(["Keep messages playful and brief; default to English."]), t1, "admin"),
        ("chat", "100255", "mode", json.dumps("shadow_draft"), t1, "admin"),
        ("primary_profile", "colleague", "toolpack", json.dumps("removed_legacy_pack"), t2, "admin"),
    ],
)
cur.executemany(
    """INSERT INTO turn_telemetry
       (chat_id, session_key, policy_profile, model, cache_ttl, terminal_action, input_tokens, output_tokens,
        cache_creation_input_tokens, cache_read_input_tokens, cost_rub, cost_usd, reasoning_tokens, tool_rounds, latency_ms, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (100042, "s1", "friend", "moonshotai/kimi-k3.1-pro", "5m", "sent", 4200, 680, 12000, 38000, 0.0, 0.082, 320, 1, 1450, t1),
        (100108, "s2", "colleague", "anthropic/claude-sonnet-5.5", "1h", "sent", 5100, 940, 18000, 62000, 0.0, 0.194, 480, 2, 2100, t1),
        (100255, "s3", "client", "anthropic/claude-sonnet-5.5", "1h", "shadow_draft", 3800, 720, 9000, 44000, 0.0, 0.141, 610, 1, 1890, t0),
    ],
)
wake_at = iso(now + datetime.timedelta(minutes=8))
cur.execute(
    """INSERT INTO scheduled_wakes (chat_id, reason, wake_at, raw_wake_at, status, urgency, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
    (100042, "peer_message", wake_at, wake_at, "pending", "normal", t0, t0),
)
cur.execute(
    """INSERT OR REPLACE INTO shadow_drafts (draft_id, chat_id, bubbles_json, notes, status, trigger_msg_id, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)""",
    ("draft-preview-1", 100255, json.dumps(["Sounds good, I will send the revised timeline tomorrow."]), "Client timeline", "pending", 881, t0),
)
cur.execute(
    """INSERT OR REPLACE INTO missions (mission_id, objective, definition_of_done, status, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?)""",
    ("mission-preview-1", "Confirm Friday dinner time", "Alex confirms a time and restaurant", "active", t1, t0),
)
con.commit()
con.close()
PYEOF

curl -fsS -X POST -H "Authorization: Bearer ${ADMIN_TOKEN}" \
  "http://127.0.0.1:${ENVOY_PORT}/admin/api/policies/reload" >/dev/null

echo ""
echo "[preview] Dashboard ready at: http://127.0.0.1:${VITE_PORT}/admin/"
echo "[preview] Login token:        ${ADMIN_TOKEN}"
echo "[preview] Press Ctrl+C to stop both Vite and Envoy."
echo ""

npm --prefix "${REPO_ROOT}/frontend" run dev -- --host 127.0.0.1 --port "${VITE_PORT}"
