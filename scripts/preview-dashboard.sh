#!/usr/bin/env bash
# Starts a disposable local preview of Envoy's Admin Dashboard:
#   1. Packages the Spring Boot JAR (skipped if already built and --rebuild is not passed)
#   2. Boots Envoy on 127.0.0.1:8770 against a fresh temp SQLite DB with ENVOY_ADMIN_TOKEN=preview-token
#   3. Seeds realistic contacts, policy overrides, 1 quarantined override, and 24h telemetry
#   4. Launches Vite dev server on http://127.0.0.1:5173/admin/ and cleans up on Ctrl+C

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENVOY_PORT="${ENVOY_PREVIEW_PORT:-8770}"
MOCK_CADENCE_PORT="${ENVOY_PREVIEW_CADENCE_PORT:-8771}"
VITE_PORT="${VITE_PREVIEW_PORT:-5173}"
ADMIN_TOKEN="${ENVOY_ADMIN_TOKEN:-preview-token}"
CONTROL_TOKEN="${ENVOY_PREVIEW_CONTROL_TOKEN:-preview-control-token}"
RO_TOKEN="${ENVOY_PREVIEW_RO_TOKEN:-preview-ro-token}"
WEBHOOK_SECRET="${ENVOY_PREVIEW_WEBHOOK_SECRET:-preview-webhook-secret}"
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
MOCK_CADENCE_PID=""
cleanup() {
  if [[ -n "${ENVOY_PID}" ]] && kill -0 "${ENVOY_PID}" 2>/dev/null; then
    echo ""
    echo "[preview] Stopping Envoy backend (PID ${ENVOY_PID})..."
    kill "${ENVOY_PID}" 2>/dev/null || true
    wait "${ENVOY_PID}" 2>/dev/null || true
  fi
  if [[ -n "${MOCK_CADENCE_PID}" ]] && kill -0 "${MOCK_CADENCE_PID}" 2>/dev/null; then
    echo "[preview] Stopping mock tg-cadence /mcp/ro stub (PID ${MOCK_CADENCE_PID})..."
    kill "${MOCK_CADENCE_PID}" 2>/dev/null || true
    wait "${MOCK_CADENCE_PID}" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

echo "[preview] Starting disposable mock tg-cadence /mcp/ro stub on 127.0.0.1:${MOCK_CADENCE_PORT}..."
python3 - "${MOCK_CADENCE_PORT}" "${RO_TOKEN}" "${CONTROL_TOKEN}" <<'PYEOF' >/tmp/envoy-ui-preview-cadence.log 2>&1 &
import json, struct, sys, time, urllib.parse, zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

port = int(sys.argv[1])
ro_token = sys.argv[2]
control_token = sys.argv[3]
ALLOWED_MEDIA_TOKENS = {t for t in (ro_token, control_token) if t}
now = int(time.time())

def _make_png(width, height, bg_rgba, accent_rgba):
    def _chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    rows = bytearray()
    cx, cy = (width - 1) / 2.0, (height - 1) / 2.0
    r_outer = (min(width, height) * 0.42) ** 2
    r_inner = (min(width, height) * 0.20) ** 2
    for y in range(height):
        rows.append(0)
        for x in range(width):
            d2 = (x - cx) ** 2 + (y - cy) ** 2
            if d2 <= r_inner:
                rows.extend((255, 255, 255, 240))
            elif d2 <= r_outer:
                rows.extend(accent_rgba)
            else:
                rows.extend(bg_rgba)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + _chunk(b"IHDR", ihdr)
        + _chunk(b"IDAT", zlib.compress(bytes(rows)))
        + _chunk(b"IEND", b"")
    )

PREVIEW_STICKERS = {
    "stk-preview-shiba": _make_png(32, 32, (254, 243, 199, 255), (217, 119, 6, 255)),
    "stk-preview-cat": _make_png(32, 32, (224, 242, 254, 255), (2, 132, 199, 255)),
    "stk-preview-coffee": _make_png(32, 32, (245, 235, 224, 255), (120, 53, 15, 255)),
}

DIALOGS = {
    100042: {
        "display_name": "Alex K",
        "username": "alex_k",
        "online_status": "online",
        "unread_count": 1,
        "daemon_in_chat": True,
        "last_daemon_in_chat_at": now - 15,
        "human_active_in_chat_recently": False,
        "active_outbound_job": {
            "job_id": "job-preview-42",
            "chat_id": 100042,
            "job_type": "send_message",
            "bubbles": [
                {"text": "Sounds great — see you around 7:30!", "reply_to_msg_id": 504},
                {"text": "I'll bring that synth playlist too."},
            ],
            "status": "typing",
            "created_at": now - 4,
            "updated_at": now - 1,
        },
        "messages": [
            {"chat_id": 100042, "msg_id": 490, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Morning! Did you end up checking out that new coffee roaster on 5th?", "timestamp": now - 9600, "ingested_at": now - 9600},
            {"chat_id": 100042, "msg_id": 491, "sender_id": 1, "is_outgoing": True, "origin": "daemon", "text": "Not yet, walked past it yesterday though — smelled amazing.", "timestamp": now - 9200, "ingested_at": now - 9200},
            {"chat_id": 100042, "msg_id": 492, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Their Ethiopian pour-over is genuinely top tier.", "timestamp": now - 8900, "ingested_at": now - 8900},
            {"chat_id": 100042, "msg_id": 493, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Also tiny reminder: you promised to send me that synth playlist!", "timestamp": now - 8840, "ingested_at": now - 8840},
            {"chat_id": 100042, "msg_id": 494, "sender_id": 1, "is_outgoing": True, "origin": "daemon", "text": "Haha fair, I'll drop the link tonight once I'm back at my desk.", "timestamp": now - 8400, "ingested_at": now - 8400},
            {"chat_id": 100042, "msg_id": 495, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Deal. How's the week looking so far?", "timestamp": now - 7200, "ingested_at": now - 7200},
            {"chat_id": 100042, "msg_id": 496, "sender_id": 1, "is_outgoing": True, "origin": "daemon", "text": "Pretty packed until Thursday afternoon, then finally breathing room.", "timestamp": now - 6600, "ingested_at": now - 6600},
            {"chat_id": 100042, "msg_id": 497, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Same here, sprint wrap-up is eating my whole Tuesday.", "timestamp": now - 5400, "ingested_at": now - 5400},
            {"chat_id": 100042, "msg_id": 498, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Makes Friday dinner feel extra earned tbh", "timestamp": now - 5350, "ingested_at": now - 5350},
            {"chat_id": 100042, "msg_id": 499, "sender_id": 1, "is_outgoing": True, "origin": "daemon", "text": "100%, counting down to it.", "timestamp": now - 4800, "ingested_at": now - 4800},
            {"chat_id": 100042, "msg_id": 500, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Hey! Still on for Friday dinner?", "timestamp": now - 1800, "ingested_at": now - 1800},
            {"chat_id": 100042, "msg_id": 501, "sender_id": 1, "is_outgoing": True, "origin": "daemon", "text": "Yeah definitely, anywhere near downtown works for me.", "timestamp": now - 1500, "ingested_at": now - 1500},
            {"chat_id": 100042, "msg_id": 502, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "", "media_type": "voice", "media_meta": {"mime_type": "audio/ogg", "duration_sec": 8}, "timestamp": now - 900, "ingested_at": now - 900},
            {"chat_id": 100042, "msg_id": 503, "sender_id": 1, "is_outgoing": True, "origin": "human", "text": "Oh nice, I love that ramen place too.", "timestamp": now - 600, "ingested_at": now - 600},
            {"chat_id": 100042, "msg_id": 504, "sender_id": 100042, "is_outgoing": False, "origin": "peer", "text": "Cool, I'll book a table for 7:30 then!", "reply_to_msg_id": 503, "timestamp": now - 120, "reactions": [{"emoticon": "🔥", "count": 1}], "ingested_at": now - 120},
        ],
    },
    100108: {
        "display_name": "Maria S",
        "username": "maria_s",
        "online_status": "recently",
        "unread_count": 0,
        "daemon_in_chat": False,
        "human_active_in_chat_recently": False,
        "messages": [
            {"chat_id": 100108, "msg_id": 601, "sender_id": 100108, "is_outgoing": False, "origin": "peer", "text": "Can we sync on the Q4 roadmap before Thursday?", "timestamp": now - 7200, "ingested_at": now - 7200},
            {"chat_id": 100108, "msg_id": 602, "sender_id": 1, "is_outgoing": True, "origin": "human", "text": "Jumping in personally — let's do 2pm tomorrow.", "timestamp": now - 6900, "ingested_at": now - 6900},
        ],
    },
    100255: {
        "display_name": "Sarah (Acme)",
        "username": "sarah_ops",
        "online_status": "offline",
        "unread_count": 1,
        "daemon_in_chat": False,
        "human_active_in_chat_recently": False,
        "messages": [
            {"chat_id": 100255, "msg_id": 880, "sender_id": 100255, "is_outgoing": False, "origin": "peer", "text": "Hi! Do you have an ETA on the revised milestone schedule?", "timestamp": now - 420, "ingested_at": now - 420},
            {"chat_id": 100255, "msg_id": 881, "sender_id": 100255, "is_outgoing": False, "origin": "peer", "text": "No rush if tomorrow is easier.", "timestamp": now - 390, "ingested_at": now - 390},
        ],
    },
    100512: {
        "display_name": "Alexey (Gym)",
        "username": "alexey_fit",
        "online_status": "recently",
        "unread_count": 0,
        "daemon_in_chat": False,
        "human_active_in_chat_recently": False,
        "messages": [
            {"chat_id": 100512, "msg_id": 910, "sender_id": 100512, "is_outgoing": False, "origin": "peer", "text": "Training moved to 7pm tomorrow", "timestamp": now - 3600, "ingested_at": now - 3600},
        ],
    },
    100618: {
        "display_name": "Dmitry (Courier)",
        "username": "dmitry_delivery",
        "online_status": "offline",
        "unread_count": 0,
        "daemon_in_chat": False,
        "human_active_in_chat_recently": False,
        "messages": [
            {"chat_id": 100618, "msg_id": 920, "sender_id": 100618, "is_outgoing": False, "origin": "peer", "text": "Package left at reception", "timestamp": now - 14400, "ingested_at": now - 14400},
        ],
    },
}

class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass
    def _send_json(self, status, obj, extra_headers=None):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/mcp" or parsed.path.startswith("/mcp/"):
            # MCP Streamable HTTP treats GET 404 as session invalidation; 405 signals SSE is unsupported.
            self._send_json(405, {"error": "method_not_allowed"}, {"Allow": "POST, DELETE"})
            return
        if not parsed.path.startswith("/media/sticker/"):
            self._send_json(404, {"error": "not_found"})
            return
        auth = self.headers.get("Authorization", "")
        token = auth[7:].strip() if auth.startswith("Bearer ") else ""
        if ALLOWED_MEDIA_TOKENS and token not in ALLOWED_MEDIA_TOKENS:
            self._send_json(401, {"error": "unauthorized"})
            return
        sticker_id = urllib.parse.unquote(parsed.path[len("/media/sticker/"):])
        png = PREVIEW_STICKERS.get(sticker_id)
        if png is None:
            self._send_json(404, {"error": "sticker_not_found", "detail": f"Unknown sticker {sticker_id}"})
            return
        self.send_response(200)
        self.send_header("Content-Type", "image/png")
        self.send_header("X-Tg-Cadence-Media-Type", "sticker")
        self.send_header("X-Tg-Cadence-Thumb", "true")
        self.send_header("Cache-Control", "private, max-age=86400")
        self.send_header("Content-Length", str(len(png)))
        self.end_headers()
        self.wfile.write(png)
    def do_DELETE(self):
        self.send_response(204)
        self.end_headers()
    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        body = json.loads(self.rfile.read(length) or b"{}")
        method = body.get("method")
        req_id = body.get("id")
        if method == "notifications/initialized":
            self.send_response(202)
            self.send_header("Mcp-Session-Id", "preview-ro-session")
            self.end_headers()
            return
        if method == "initialize":
            result = {
                "protocolVersion": "2025-03-26",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "preview-tg-cadence", "version": "1.0.0"},
            }
        elif method == "tools/call":
            params = body.get("params") or {}
            name = params.get("name")
            args = params.get("arguments") or {}
            if name == "get_inbox_status":
                dialogs = [
                    {
                        "chat_id": cid,
                        "display_name": d["display_name"],
                        "username": d["username"],
                        "unread_count": d["unread_count"],
                        "last_message_at": d["messages"][-1]["timestamp"] if d["messages"] else None,
                    }
                    for cid, d in DIALOGS.items()
                ]
                payload = {"dialogs": dialogs, "has_more": False}
            elif name == "read_chat":
                cid = int(args.get("chat_id", 0))
                limit = int(args.get("limit") or 30)
                after_id = args.get("after_msg_id")
                before_id = args.get("before_msg_id")
                d = DIALOGS.get(cid, {"display_name": f"Chat {cid}", "username": None, "unread_count": 0, "daemon_in_chat": False, "human_active_in_chat_recently": False, "messages": []})
                msgs = list(d["messages"])
                if after_id is not None:
                    msgs = [m for m in msgs if m["msg_id"] > int(after_id)]
                if before_id is not None:
                    msgs = [m for m in msgs if m["msg_id"] < int(before_id)]
                msgs = msgs[-limit:]
                payload = {
                    "chat_id": cid,
                    "display_name": d["display_name"],
                    "username": d["username"],
                    "online_status": d.get("online_status"),
                    "is_typing": False,
                    "unread_count": d["unread_count"],
                    "human_active_in_chat_recently": d["human_active_in_chat_recently"],
                    "human_takeover_until": d.get("human_takeover_until"),
                    "daemon_in_chat": d["daemon_in_chat"],
                    "last_daemon_in_chat_at": d.get("last_daemon_in_chat_at"),
                    "active_outbound_job": d.get("active_outbound_job"),
                    "messages": msgs,
                    "has_more": False,
                    "next_before_msg_id": msgs[0]["msg_id"] if msgs else None,
                    "next_after_msg_id": msgs[-1]["msg_id"] if msgs else None,
                }
            elif name == "send_human_message":
                cid = int(args.get("chat_id", 0))
                text = str(args.get("text") or "").strip()
                reply_to = args.get("reply_to_msg_id")
                mark_read = bool(args.get("mark_read", True))
                d = DIALOGS.setdefault(cid, {"display_name": f"Chat {cid}", "username": None, "unread_count": 0, "daemon_in_chat": False, "human_active_in_chat_recently": False, "messages": []})
                ts = int(time.time())
                next_id = max((m["msg_id"] for m in d["messages"]), default=1000) + 1
                cancelled_jobs = 1 if d.get("active_outbound_job") else 0
                d["active_outbound_job"] = None
                if mark_read:
                    d["unread_count"] = 0
                d["last_human_message_at"] = ts
                d["messages"].append({
                    "chat_id": cid,
                    "msg_id": next_id,
                    "sender_id": 1,
                    "is_outgoing": True,
                    "origin": "human",
                    "text": text,
                    "reply_to_msg_id": int(reply_to) if reply_to is not None else None,
                    "timestamp": ts,
                    "ingested_at": ts,
                })
                payload = {
                    "status": "sent",
                    "chat_id": cid,
                    "msg_id": next_id,
                    "timestamp": ts,
                    "origin": "human",
                    "cancelled_jobs": cancelled_jobs,
                }
            else:
                payload = {}
            result = {"content": [{"type": "text", "text": json.dumps(payload)}], "isError": False}
        else:
            result = {}
        resp = json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Mcp-Session-Id", "preview-ro-session")
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)

ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
PYEOF
MOCK_CADENCE_PID=$!

echo "[preview] Starting Envoy backend on 127.0.0.1:${ENVOY_PORT} (DB: ${DB_PATH})..."
java --enable-native-access=ALL-UNNAMED -jar "${JAR_PATH}" \
  --spring.datasource.url="jdbc:sqlite:${DB_PATH}" \
  --envoy.policy.config-path="${REPO_ROOT}/config/policies.yaml" \
  --envoy.admin.token="${ADMIN_TOKEN}" \
  --envoy.admin.cookie-secure=false \
  --envoy.tg-cadence.base-url="http://127.0.0.1:${MOCK_CADENCE_PORT}" \
  --envoy.tg-cadence.control-token="${CONTROL_TOKEN}" \
  --envoy.tg-cadence.ro-token="${RO_TOKEN}" \
  --envoy.webhook.secret="${WEBHOOK_SECRET}" \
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
        ("primary_profile", "client", "style_profile", json.dumps("library:client-concise"), t1, "admin"),
        ("chat", "100108", "style_profile", json.dumps("off"), t1, "admin"),
        ("chat", "100042", "pickup_curve.availability_windows", json.dumps(["09:00-23:59"]), t1, "mcp"),
        ("chat", "100042", "instructions", json.dumps(["Keep messages playful and brief; default to English."]), t1, "admin"),
        ("chat", "100255", "mode", json.dumps("shadow_draft"), t1, "admin"),
        ("primary_profile", "colleague", "toolpack", json.dumps("removed_legacy_pack"), t2, "admin"),
    ],
)
cur.executemany(
    """INSERT INTO turn_telemetry
       (chat_id, session_key, policy_profile, model, cache_ttl, terminal_action, executed_actions_json, input_tokens, output_tokens,
        cache_creation_input_tokens, cache_read_input_tokens, cost_rub, cost_usd, reasoning_tokens, tool_rounds, latency_ms, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (100042, "s1", "friend", "moonshotai/kimi-k3.1-pro", "5m", "write_batch", json.dumps(["send_reaction", "send_message", "send_sticker"]), 4350, 740, 0, 41000, 0.0, 0.089, 340, 1, 1520, t0),
        (100042, "s1", "friend", "moonshotai/kimi-k3.1-pro", "5m", "send_message", json.dumps(["send_message"]), 4200, 680, 12000, 38000, 0.0, 0.082, 320, 1, 1450, t1),
        (100108, "s2", "colleague", "anthropic/claude-sonnet-5.5", "1h", "send_message", json.dumps(["send_message"]), 5100, 940, 18000, 62000, 0.0, 0.194, 480, 2, 2100, t1),
        (100255, "s3", "client", "anthropic/claude-sonnet-5.5", "1h", "save_shadow_draft", json.dumps(["save_shadow_draft"]), 3800, 720, 9000, 44000, 0.0, 0.141, 610, 1, 1890, t0),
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
temp_autonomy_deadline = iso(now + datetime.timedelta(hours=4))
cur.executemany(
    """INSERT OR REPLACE INTO missions (mission_id, objective, definition_of_done, status, deadline_at, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)""",
    [
        ("mission-preview-1", "Confirm Friday dinner time", "Alex confirms a time and restaurant", "active", None, t1, t0),
        ("mission-preview-2", "Confirm Saturday hike pickup point", "Pickup time and location confirmed", "active", temp_autonomy_deadline, t1, t0),
    ],
)
cur.executemany(
    """INSERT OR REPLACE INTO directives
       (directive_id, mission_id, chat_id, display_name, instruction, definition_of_done, one_shot, status, wrap_up_only, temporary_autonomy, deadline_at, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        ("dir-preview-1", "mission-preview-1", 100042, "Alex K", "Confirm Friday dinner time and restaurant", "Time & place confirmed", 0, "active", 0, 0, None, t1, t0),
        ("dir-preview-2", "mission-preview-2", 100399, "Chat 100399", "Confirm Saturday hike pickup point and time before tonight", "Pickup time and location confirmed", 1, "active", 0, 1, temp_autonomy_deadline, t1, t0),
    ],
)
cur.execute(
    """INSERT OR REPLACE INTO media_artifacts
       (chat_id, msg_id, media_type, mime_type, size_bytes, duration_sec, transcript, tone_note, provider, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    (100042, 502, "voice", "audio/ogg", 14200, 8.0, "How about that ramen spot near the park around seven thirty?", "enthusiastic", "preview", t1, t1),
)
cur.execute(
    """INSERT OR REPLACE INTO chat_style_profiles
       (chat_id, curated_json, metrics_json, status, source_sample_turns, source_latest_msg_id, curated_model, curated_at, pinned, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    (
        100042,
        json.dumps({
            "pragmatic_notes": [
                "Splits playful banter into 2–3 short lowercase bubbles without trailing periods",
                "Uses native quote-replies when circling back to an earlier question in a multi-topic burst",
                "Drops a quick fire or laugh reaction instead of sending filler one-word acknowledgments",
            ],
            "excerpts": [
                {
                    "snippet_id": "s1",
                    "slot": "multi_bubble_reply",
                    "why": "Shows natural 2-bubble rhythm and warm casual pacing without formal punctuation",
                    "messages": [
                        {"msg_id": 490, "role": "peer", "timestamp": int(now.timestamp()) - 9600, "text": "Morning! Did you end up checking out that new coffee roaster on 5th?", "reactions": []},
                        {"msg_id": 491, "role": "owner", "timestamp": int(now.timestamp()) - 9540, "text": "not yet, walked past it yesterday though", "reactions": []},
                        {"msg_id": 492, "role": "owner", "timestamp": int(now.timestamp()) - 9525, "text": "smelled dangerously good tbh", "reactions": [{"emoji": "🔥", "count": 1, "chosen": False}]},
                    ],
                },
                {
                    "snippet_id": "s2",
                    "slot": "quote_reply",
                    "why": "Demonstrates native quote-replying to a specific reminder inside a two-message peer burst",
                    "messages": [
                        {"msg_id": 493, "role": "peer", "timestamp": int(now.timestamp()) - 8900, "text": "Their Ethiopian pour-over is genuinely top tier.", "reactions": []},
                        {"msg_id": 494, "role": "peer", "timestamp": int(now.timestamp()) - 8840, "text": "Also tiny reminder: you promised to send me that synth playlist!", "reactions": []},
                        {"msg_id": 495, "role": "owner", "timestamp": int(now.timestamp()) - 8400, "text": "haha fair, dropping the link tonight once I'm back at my desk", "reply_to_msg_id": 494, "reactions": []},
                    ],
                },
                {
                    "snippet_id": "s3",
                    "slot": "concise_or_reaction",
                    "why": "Illustrates brief closure with a reaction rather than dragging out the thread",
                    "messages": [
                        {"msg_id": 503, "role": "owner", "timestamp": int(now.timestamp()) - 600, "text": "oh nice, I love that ramen place too", "reactions": []},
                        {"msg_id": 504, "role": "peer", "timestamp": int(now.timestamp()) - 120, "text": "Cool, I'll book a table for 7:30 then!", "reply_to_msg_id": 503, "reactions": [{"emoji": "🔥", "count": 1, "chosen": True}]},
                    ],
                },
            ],
            "top_emojis": ["🔥", "😂", "👀"],
            "top_reactions": ["🔥", "👍", "😂"],
        }),
        json.dumps({
            "mean_bubbles": 2.15,
            "median_bubble_chars": 38.0,
            "lowercase_frac": 0.84,
            "trailing_period_frac": 0.12,
            "emoji_rate": 0.22,
            "sticker_share": 0.04,
            "reaction_rate": 0.19,
        }),
        "ready",
        48,
        503,
        "anthropic/claude-sonnet-5.5",
        t1,
        0,
        t1,
    ),
)
cur.executemany(
    """INSERT OR REPLACE INTO sticker_visual_cache
       (sticker_id, sticker_set_name, sticker_emoji, animated, visual_summary, vision_model, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (
            "stk-preview-shiba",
            "ShibaPack",
            "🐶",
            0,
            "Smiling shiba giving an enthusiastic thumbs up",
            "google/gemini-3-flash-preview",
            t1,
            t1,
        ),
        (
            "stk-preview-cat",
            "CatPack",
            "😼",
            1,
            "Smug animated cat sipping tea with raised eyebrow",
            "google/gemini-3-flash-preview",
            t1,
            t1,
        ),
        (
            "stk-preview-coffee",
            "CafeVibes",
            "☕",
            0,
            "Steaming espresso cup with tiny heart foam",
            "google/gemini-3-flash-preview",
            t1,
            t1,
        ),
    ],
)
cur.execute(
    """INSERT OR REPLACE INTO chat_pragmatics_profiles
       (chat_id, stickers_json, emojis_json, reactions_json, status, source_sample_msgs, source_latest_msg_id, curated_model, curated_at, pinned, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    (
        100042,
        json.dumps([
            {
                "sticker_id": "stk-preview-shiba",
                "sticker_set_name": "ShibaPack",
                "sticker_emoji": "🐶",
                "animated": False,
                "owner_send_count": 7,
                "when_to_use": "agreeing enthusiastically to dinner or hangout plans",
                "tone": "playful",
                "disabled": False,
            },
            {
                "sticker_id": "stk-preview-coffee",
                "sticker_set_name": "CafeVibes",
                "sticker_emoji": "☕",
                "animated": False,
                "owner_send_count": 4,
                "when_to_use": "morning check-ins or suggesting grabbing coffee",
                "tone": "warm",
                "disabled": False,
            },
            {
                "sticker_id": "stk-preview-cat",
                "sticker_set_name": "CatPack",
                "sticker_emoji": "😼",
                "animated": True,
                "owner_send_count": 3,
                "when_to_use": "teasing back after a dry or sarcastic joke",
                "tone": "ironic",
                "disabled": True,
            },
        ]),
        json.dumps([
            {
                "emoji": "✨",
                "owner_send_count": 11,
                "meaning_and_register": "dry ironic emphasis rather than sincere sparkle",
            },
            {
                "emoji": "🔥",
                "owner_send_count": 9,
                "meaning_and_register": "genuine hype for food spots, playlists, or weekend plans",
            },
        ]),
        json.dumps([
            {
                "emoji": "🔥",
                "owner_reaction_count": 12,
                "when_to_use": "genuine hype on food spots, playlists, or weekend plans",
            },
            {
                "emoji": "👍",
                "owner_reaction_count": 8,
                "when_to_use": "brisk logistics acknowledgment when no reply bubble is needed",
            },
        ]),
        "ready",
        18,
        503,
        "anthropic/claude-sonnet-5.5",
        t1,
        0,
        t1,
    ),
)
cur.executemany(
    """INSERT OR REPLACE INTO style_library_profiles
       (slug, name, description, curated_json, metrics_json, pragmatics_json, source_meta_json, curated_model, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (
            "client-concise",
            "Client Concise",
            "Clear, warm, low-friction business voice extracted from past client dialogs with zero internal jargon.",
            json.dumps({
                "pragmatic_notes": [
                    "Opens with a brief courteous acknowledgment before giving a concrete next step or timeline",
                    "Keeps replies to 1–2 crisp sentences with standard capitalization and punctuation",
                    "Never overcommits dates or pricing; asks one clarifying question when scope is ambiguous",
                ],
                "excerpts": [
                    {
                        "snippet_id": "lib_c1",
                        "slot": "multi_bubble_reply",
                        "why": "Shows courteous confirmation and clear next-step framing",
                        "messages": [
                            {"msg_id": 1, "role": "peer", "timestamp": 0, "text": "Hi! Could we move tomorrow's sync to 3pm?", "reactions": []},
                            {"msg_id": 2, "role": "owner", "timestamp": 0, "text": "Hi [Name], 3pm works on my side.", "reactions": []},
                            {"msg_id": 3, "role": "owner", "timestamp": 0, "text": "I'll update the invite shortly and send over the latest deck beforehand.", "reactions": []},
                        ],
                    },
                    {
                        "snippet_id": "lib_c2",
                        "slot": "quote_reply",
                        "why": "Demonstrates clean scoping without committing unverified estimates",
                        "messages": [
                            {"msg_id": 4, "role": "peer", "timestamp": 0, "text": "Can we also fold the billing export into this sprint?", "reactions": []},
                            {"msg_id": 5, "role": "owner", "timestamp": 0, "text": "Let me check our current sprint capacity first and get back to you by EOD with a realistic date.", "reply_to_msg_id": 4, "reactions": []},
                        ],
                    },
                ],
                "top_emojis": ["👍"],
                "top_reactions": ["👍"],
            }),
            json.dumps({
                "mean_bubbles": 1.4,
                "median_bubble_chars": 64.0,
                "lowercase_frac": 0.05,
                "trailing_period_frac": 0.88,
                "emoji_rate": 0.06,
                "sticker_share": 0.0,
                "reaction_rate": 0.14,
            }),
            json.dumps({
                "stickers": [],
                "emojis": [
                    {"emoji": "👍", "owner_send_count": 6, "meaning_and_register": "polite, brisk confirmation on logistics", "disabled": False},
                ],
                "reactions": [
                    {"emoji": "👍", "owner_reaction_count": 9, "when_to_use": "acknowledging a confirmed meeting time or received file", "disabled": False},
                ],
            }),
            json.dumps({"source_chat_count": 3, "lookback_days": 180}),
            "anthropic/claude-sonnet-5.5",
            t2,
            t1,
        ),
        (
            "colleague-warm",
            "Colleague Warm",
            "Direct, collaborative team voice with occasional dry humor and short status updates.",
            json.dumps({
                "pragmatic_notes": [
                    "Gets straight to the technical point in 1–2 tight bubbles without stiff formalities",
                    "Uses quick thumbs-up reactions on FYI updates instead of redundant 'got it' replies",
                ],
                "excerpts": [
                    {
                        "snippet_id": "lib_w1",
                        "slot": "multi_bubble_reply",
                        "why": "Shows crisp collaborative handoff",
                        "messages": [
                            {"msg_id": 1, "role": "peer", "timestamp": 0, "text": "Pushed the migration fix to staging, mind sanity-checking?", "reactions": []},
                            {"msg_id": 2, "role": "owner", "timestamp": 0, "text": "On it — checking logs now, will ping in 10 mins.", "reactions": []},
                        ],
                    },
                ],
                "top_emojis": ["👀", "👍"],
                "top_reactions": ["👍", "🔥"],
            }),
            json.dumps({
                "mean_bubbles": 1.6,
                "median_bubble_chars": 48.0,
                "lowercase_frac": 0.25,
                "trailing_period_frac": 0.45,
                "emoji_rate": 0.12,
                "sticker_share": 0.0,
                "reaction_rate": 0.28,
            }),
            json.dumps({
                "stickers": [],
                "emojis": [
                    {"emoji": "👀", "owner_send_count": 8, "meaning_and_register": "signaling active review or curiosity on a PR/thread", "disabled": False},
                ],
                "reactions": [
                    {"emoji": "👍", "owner_reaction_count": 14, "when_to_use": "quick ack on an FYI status update", "disabled": False},
                    {"emoji": "🔥", "owner_reaction_count": 5, "when_to_use": "celebrating a clean fix or launch", "disabled": False},
                ],
            }),
            json.dumps({"source_chat_count": 2, "lookback_days": 180}),
            "anthropic/claude-sonnet-5.5",
            t2,
            t1,
        ),
    ],
)

con.execute(
    """INSERT OR REPLACE INTO config_overrides (config_key, value_text, updated_at, updated_by)
       VALUES (?, ?, ?, ?)""",
    (
        "owner_profile",
        "## Public Identity\n- Name: Alex (Preview)\n- Location / Timezone: UTC+3\n\n## Global Escalation & Communication Boundaries\n- Never commit to financial transfers, loans, or binding deadlines; escalate instead.",
        t1,
        "admin",
    ),
)

con.executemany(
    """INSERT OR REPLACE INTO llm_model_catalog_providers
       (provider_name, preset, status, model_count, fetched_at, error_message)
       VALUES (?, ?, ?, ?, ?, ?)""",
    [
        ("openrouter", "openrouter", "ok", 3, t0, None),
        ("google", "google", "ok", 1, t0, None),
    ],
)

con.executemany(
    """INSERT OR REPLACE INTO llm_model_catalog_entries
       (provider_name, model_id, display_name, context_length, input_modalities_json,
        output_modalities_json, prompt_price_per_million, completion_price_per_million, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
    [
        (
            "openrouter",
            "anthropic/claude-sonnet-5.5",
            "Anthropic: Claude Sonnet 5.5",
            200000,
            json.dumps(["text", "image"]),
            json.dumps(["text"]),
            3.0,
            15.0,
            t0,
        ),
        (
            "openrouter",
            "google/gemini-3-flash-preview",
            "Google: Gemini 3 Flash Preview",
            1048576,
            json.dumps(["text", "image", "audio"]),
            json.dumps(["text"]),
            0.15,
            0.60,
            t0,
        ),
        (
            "openrouter",
            "moonshotai/kimi-k3.1-pro",
            "MoonshotAI: Kimi K3.1 Pro",
            262144,
            json.dumps(["text", "image"]),
            json.dumps(["text"]),
            0.60,
            2.50,
            t0,
        ),
        (
            "google",
            "gemini-3-flash-preview",
            "Gemini 3 Flash Preview",
            1048576,
            None,
            None,
            None,
            None,
            t0,
        ),
    ],
)
con.commit()
con.close()
PYEOF

curl -fsS -X POST -H "Authorization: Bearer ${ADMIN_TOKEN}" \
  "http://127.0.0.1:${ENVOY_PORT}/admin/api/policies/reload" >/dev/null

python3 - "${ENVOY_PORT}" "${WEBHOOK_SECRET}" "${DB_PATH}" <<'PYEOF'
import datetime, hashlib, hmac, json, sqlite3, sys, time, urllib.request

port, secret, db_path = int(sys.argv[1]), sys.argv[2], sys.argv[3]
now_ts = int(time.time())
payload = json.dumps({
    "event": "human_takeover",
    "chat_id": 100255,
    "trigger_reason": "outgoing_message",
    "last_human_activity_at": now_ts,
    "human_takeover_until": now_ts + 5,
    "timestamp": now_ts,
}).encode("utf-8")
ts_str = str(now_ts)
sig = hmac.new(secret.encode("utf-8"), f"{ts_str}.".encode("utf-8") + payload, hashlib.sha256).hexdigest()
req = urllib.request.Request(
    f"http://127.0.0.1:{port}/webhooks/tg-cadence",
    data=payload,
    headers={
        "Content-Type": "application/json",
        "X-Webhook-Timestamp": ts_str,
        "X-Webhook-Signature-V2": sig,
    },
    method="POST",
)
urllib.request.urlopen(req, timeout=5).read()
time.sleep(0.3)

now = datetime.datetime.now(datetime.timezone.utc)
iso = lambda dt: dt.strftime("%Y-%m-%dT%H:%M:%SZ")
t0 = iso(now)
raw_wake = iso(now + datetime.timedelta(seconds=25))
clamped_wake = iso(now + datetime.timedelta(minutes=15))
con = sqlite3.connect(db_path)
con.execute(
    """INSERT INTO scheduled_wakes (chat_id, reason, wake_at, raw_wake_at, status, urgency, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
    (100255, "incoming_burst", clamped_wake, raw_wake, "pending", "normal", t0, t0),
)
con.commit()
con.close()
PYEOF

echo ""
echo "[preview] Dashboard ready at: http://127.0.0.1:${VITE_PORT}/admin/"
echo "[preview] Login token:        ${ADMIN_TOKEN}"
echo "[preview] Press Ctrl+C to stop both Vite and Envoy."
echo ""

npm --prefix "${REPO_ROOT}/frontend" run dev -- --host 127.0.0.1 --port "${VITE_PORT}"
