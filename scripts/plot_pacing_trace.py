#!/usr/bin/env python3
"""Visualize Envoy OfflinePacingSimulator --trace-out JSON traces (ADR 0005 §5).

Generates a zero-dependency, self-contained interactive HTML dashboard with:
  - 4 synced zoomable timeline tracks (messages/replies swimlane, exact
    exponential focus(t) curve, LLM/typing/in_chat/online state strip, and
    dwell/patience track) with auto-segmented session jump and quiet-hours shading
  - Log-scale ECDF comparing all sweep scenarios against authentic human replies
  - Regime-split breakdown (in_chat / warm / cold / quiet_clamped)
  - 24-hour local-time activity & online presence clock

Optionally exports static PNG figures via matplotlib when --png-dir is passed
and matplotlib is installed.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Any


HTML_TEMPLATE = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>Envoy Pacing Simulator Dashboard</title>
<style>
  :root {
    --bg: #0d1117;
    --panel: #161b22;
    --panel-2: #1c222b;
    --border: #30363d;
    --text: #e6edf3;
    --muted: #8b949e;
    --accent: #58a6ff;
    --green: #3fb950;
    --cyan: #39c5cf;
    --amber: #d29922;
    --red: #f85149;
    --purple: #a371f7;
    --pink: #f778ba;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    padding: 16px 20px 40px;
    background: var(--bg);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
    font-size: 13px;
    line-height: 1.45;
  }
  header {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
    margin-bottom: 14px;
    border-bottom: 1px solid var(--border);
    padding-bottom: 10px;
  }
  h1 {
    margin: 0;
    font-size: 18px;
    font-weight: 600;
    letter-spacing: -0.01em;
  }
  .meta {
    color: var(--muted);
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 11.5px;
  }
  .controls {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 10px 12px;
    margin-bottom: 14px;
  }
  .ctrl-group {
    display: flex;
    align-items: center;
    gap: 6px;
  }
  .ctrl-group label {
    color: var(--muted);
    font-size: 12px;
    font-weight: 500;
  }
  select, button {
    background: var(--panel-2);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 6px;
    padding: 5px 9px;
    font-size: 12.5px;
    cursor: pointer;
  }
  select:hover, button:hover {
    border-color: var(--accent);
  }
  button.primary {
    background: #1f6feb;
    border-color: #388bfd;
    color: #fff;
  }
  .checkbox-wrap {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    color: var(--text);
    font-size: 12px;
    cursor: pointer;
    user-select: none;
  }
  .kpis {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(185px, 1fr));
    gap: 10px;
    margin-bottom: 14px;
  }
  .kpi {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 10px 12px;
  }
  .kpi .label {
    color: var(--muted);
    font-size: 11px;
    text-transform: uppercase;
    letter-spacing: 0.04em;
  }
  .kpi .val {
    font-size: 16px;
    font-weight: 600;
    margin-top: 3px;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  }
  .kpi .sub {
    color: var(--muted);
    font-size: 11px;
    margin-top: 2px;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  }
  .panel {
    background: var(--panel);
    border: 1px solid var(--border);
    border-radius: 8px;
    padding: 12px 14px;
    margin-bottom: 14px;
  }
  .panel-head {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 8px;
  }
  .panel-title {
    font-weight: 600;
    font-size: 13.5px;
  }
  .legend {
    display: flex;
    flex-wrap: wrap;
    gap: 10px;
    font-size: 11.5px;
    color: var(--muted);
  }
  .leg-item {
    display: inline-flex;
    align-items: center;
    gap: 5px;
  }
  .swatch {
    width: 10px;
    height: 10px;
    border-radius: 2px;
    display: inline-block;
  }
  .swatch.dot { border-radius: 50%; }
  .track-wrap {
    position: relative;
    margin-bottom: 6px;
  }
  .track-label {
    font-size: 11.5px;
    color: var(--muted);
    margin: 4px 0 3px;
    display: flex;
    justify-content: space-between;
  }
  canvas.timeline {
    width: 100%;
    display: block;
    background: #0b0f14;
    border: 1px solid #21262d;
    border-radius: 6px;
    cursor: crosshair;
  }
  .hint {
    color: var(--muted);
    font-size: 11px;
    margin-top: 6px;
  }
  .grid-2 {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(420px, 1fr));
    gap: 14px;
  }
  canvas.chart {
    width: 100%;
    display: block;
    background: #0b0f14;
    border: 1px solid #21262d;
    border-radius: 6px;
  }
  table {
    width: 100%;
    border-collapse: collapse;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 12px;
  }
  th, td {
    text-align: left;
    padding: 6px 8px;
    border-bottom: 1px solid #21262d;
  }
  th {
    color: var(--muted);
    font-weight: 500;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
    font-size: 11.5px;
  }
  .badge {
    display: inline-block;
    padding: 1px 6px;
    border-radius: 999px;
    font-size: 11px;
    font-weight: 600;
  }
  .b-in_chat { background: rgba(63,185,80,0.18); color: #3fb950; }
  .b-warm { background: rgba(88,166,255,0.18); color: #58a6ff; }
  .b-cold { background: rgba(210,153,34,0.18); color: #d29922; }
  .b-quiet_clamped { background: rgba(163,113,247,0.2); color: #a371f7; }
  #tooltip {
    position: fixed;
    pointer-events: none;
    display: none;
    z-index: 1000;
    max-width: 360px;
    background: rgba(13, 17, 23, 0.96);
    border: 1px solid var(--accent);
    border-radius: 8px;
    padding: 9px 11px;
    font-size: 11.5px;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    box-shadow: 0 10px 28px rgba(0,0,0,0.55);
    white-space: pre-line;
  }
</style>
</head>
<body>
<header>
  <div>
    <h1>Envoy Offline Pacing Dashboard</h1>
    <div class="meta" id="metaLine"></div>
  </div>
  <div class="meta" id="windowLine"></div>
</header>

<div class="controls">
  <div class="ctrl-group">
    <label for="chatSelect">Chat</label>
    <select id="chatSelect"></select>
  </div>
  <div class="ctrl-group">
    <label for="scenarioSelect">Scenario</label>
    <select id="scenarioSelect"></select>
  </div>
  <div class="ctrl-group">
    <label for="sessionSelect">Session</label>
    <button id="prevSessionBtn" title="Previous session">&lt;</button>
    <select id="sessionSelect"></select>
    <button id="nextSessionBtn" title="Next session">&gt;</button>
  </div>
  <button id="fullSpanBtn">Full Span</button>
  <button id="resetZoomBtn">Reset Session Zoom</button>
  <label class="checkbox-wrap">
    <input type="checkbox" id="overlaySweepCb" checked />
    Overlay all sweep scenarios on focus(t)
  </label>
</div>

<div class="kpis" id="kpiGrid"></div>

<div class="panel">
  <div class="panel-head">
    <div class="panel-title">Synced Multi-Track Pacing Timeline</div>
    <div class="legend">
      <span class="leg-item"><span class="swatch dot" style="background:#58a6ff"></span>Peer msg</span>
      <span class="leg-item"><span class="swatch dot" style="background:#39c5cf"></span>Read ✓✓</span>
      <span class="leg-item"><span class="swatch dot" style="background:#3fb950"></span>Sim 1st reply</span>
      <span class="leg-item"><span class="swatch" style="background:#d29922;transform:rotate(45deg)"></span>Human reply</span>
      <span class="leg-item"><span class="swatch" style="background:rgba(163,113,247,0.45)"></span>LLM</span>
      <span class="leg-item"><span class="swatch" style="background:rgba(88,166,255,0.65)"></span>Typing</span>
      <span class="leg-item"><span class="swatch" style="background:rgba(63,185,80,0.55)"></span>In-chat hold</span>
      <span class="leg-item"><span class="swatch" style="background:rgba(210,153,34,0.40)"></span>Online linger</span>
      <span class="leg-item"><span class="swatch" style="background:rgba(139,148,158,0.18)"></span>Quiet hours</span>
    </div>
  </div>

  <div class="track-wrap">
    <div class="track-label"><span>1. Messages &amp; Replies Swimlane (Peer vs. Simulated vs. Actual Human)</span><span id="swimInfo"></span></div>
    <canvas id="cvMessages" class="timeline" height="120"></canvas>
  </div>
  <div class="track-wrap">
    <div class="track-label"><span>2. Continuous focus(t) Curve [0.0 – 1.0] (Exact Exponential Decay)</span><span id="focusInfo"></span></div>
    <canvas id="cvFocus" class="timeline" height="150"></canvas>
  </div>
  <div class="track-wrap">
    <div class="track-label"><span>3. Presence &amp; Viewport State Strip (LLM / Typing / In-Chat Hold / Online Linger)</span><span id="stateInfo"></span></div>
    <canvas id="cvState" class="timeline" height="112"></canvas>
  </div>
  <div class="track-wrap">
    <div class="track-label"><span>4. Turn Classifier: Dwell Boost &amp; Patience [0.0 – 1.0]</span><span id="clfInfo"></span></div>
    <canvas id="cvClf" class="timeline" height="96"></canvas>
  </div>
  <div class="hint">Drag horizontally on any timeline track to zoom in &middot; Scroll wheel to zoom around cursor &middot; Shift+drag to pan &middot; Double-click to reset view &middot; Hover any turn for full details.</div>
</div>

<div class="grid-2">
  <div class="panel">
    <div class="panel-head">
      <div class="panel-title">Log-Scale ECDF: Time-to-First-Reply (Sim Sweep vs. Human)</div>
      <div class="legend" id="ecdfLegend"></div>
    </div>
    <canvas id="cvEcdf" class="chart" height="270"></canvas>
  </div>
  <div class="panel">
    <div class="panel-head">
      <div class="panel-title">24-Hour Local Activity Clock (Simulated vs. Human Replies)</div>
      <div class="legend">
        <span class="leg-item"><span class="swatch" style="background:#3fb950"></span>Sim turns</span>
        <span class="leg-item"><span class="swatch" style="background:#d29922"></span>Human replies</span>
        <span class="leg-item"><span class="swatch" style="background:rgba(139,148,158,0.18)"></span>Quiet hours</span>
      </div>
    </div>
    <canvas id="cvClock" class="chart" height="270"></canvas>
  </div>
</div>

<div class="panel">
  <div class="panel-head">
    <div class="panel-title">Regime-Split Breakdown (Selected Chat &amp; Scenario — p10 / p50 / p90 in seconds)</div>
    <div class="meta" id="regimeMeta"></div>
  </div>
  <table>
    <thead>
      <tr>
        <th>Regime</th>
        <th>Turns</th>
        <th>Share</th>
        <th>Time-to-Read (p10 / p50 / p90)</th>
        <th>Time-to-First-Reply (p10 / p50 / p90)</th>
        <th>In-Chat Dwell (p10 / p50 / p90)</th>
        <th>Mean Focus (Pre → Post)</th>
      </tr>
    </thead>
    <tbody id="regimeBody"></tbody>
  </table>
</div>

<div id="tooltip"></div>

<script>
const TRACE = __TRACE_JSON__;
const SESSION_GAP_MS = __SESSION_GAP_MS__;

const SCENARIO_COLORS = {
  "baseline": "#58a6ff",
  "dwell=low": "#f778ba",
  "dwell=normal": "#39c5cf",
  "dwell=high": "#3fb950"
};
const FALLBACK_PALETTE = ["#58a6ff", "#f778ba", "#39c5cf", "#3fb950", "#a371f7", "#ff7b72", "#79c0ff"];
function scenarioColor(label, idx) {
  if (SCENARIO_COLORS[label]) return SCENARIO_COLORS[label];
  return FALLBACK_PALETTE[idx % FALLBACK_PALETTE.length];
}

function parseTzOffsetMin(tz) {
  if (!tz) return 0;
  if (tz === "Z" || tz === "UTC") return 0;
  const m = /^([+-])(\d{2}):?(\d{2})$/.exec(tz.trim());
  if (m) {
    const sign = m[1] === "-" ? -1 : 1;
    return sign * (parseInt(m[2], 10) * 60 + parseInt(m[3], 10));
  }
  return 0;
}

const TZ_OFFSET_MIN = parseTzOffsetMin(TRACE.timezone);
const TZ_OFFSET_MS = TZ_OFFSET_MIN * 60 * 1000;
const HALF_LIFE_MS = Math.max(1, (TRACE.focus_half_life_sec || 240) * 1000);

function localParts(ms) {
  const d = new Date(ms + TZ_OFFSET_MS);
  return {
    y: d.getUTCFullYear(),
    mo: d.getUTCMonth() + 1,
    day: d.getUTCDate(),
    h: d.getUTCHours(),
    m: d.getUTCMinutes(),
    s: d.getUTCSeconds()
  };
}
function pad2(n) { return n < 10 ? "0" + n : "" + n; }
function fmtLocalDateTime(ms) {
  const p = localParts(ms);
  return `${p.y}-${pad2(p.mo)}-${pad2(p.day)} ${pad2(p.h)}:${pad2(p.m)}:${pad2(p.s)}`;
}
function fmtLocalShort(ms, spanMs) {
  const p = localParts(ms);
  if (spanMs > 36 * 3600 * 1000) return `${pad2(p.mo)}-${pad2(p.day)} ${pad2(p.h)}:${pad2(p.m)}`;
  if (spanMs > 1800 * 1000) return `${pad2(p.h)}:${pad2(p.m)}`;
  return `${pad2(p.h)}:${pad2(p.m)}:${pad2(p.s)}`;
}
function fmtDur(sec) {
  if (sec == null || !isFinite(sec)) return "-";
  if (sec < 60) return sec.toFixed(1) + "s";
  if (sec < 3600) return (sec / 60).toFixed(1) + "m";
  return (sec / 3600).toFixed(2) + "h";
}
function quantile(vals, q) {
  if (!vals || !vals.length) return null;
  const s = vals.slice().sort((a, b) => a - b);
  if (s.length === 1) return s[0];
  const pos = q * (s.length - 1);
  const lo = Math.floor(pos), hi = Math.ceil(pos);
  if (lo === hi) return s[lo];
  return s[lo] + (pos - lo) * (s[hi] - s[lo]);
}
function fmtQ(vals) {
  if (!vals || !vals.length) return "- (n=0)";
  return `${quantile(vals,0.1).toFixed(1)} / ${quantile(vals,0.5).toFixed(1)} / ${quantile(vals,0.9).toFixed(1)}`;
}
function parseAvailWindows(specs) {
  const out = [];
  for (const s of (specs || [])) {
    const m = /^(\d{2}):(\d{2})-(\d{2}):(\d{2})$/.exec(s.trim());
    if (m) {
      out.push({
        start: parseInt(m[1], 10) * 60 + parseInt(m[2], 10),
        end: parseInt(m[3], 10) * 60 + parseInt(m[4], 10)
      });
    }
  }
  return out;
}
function isAvailableMinute(windows, minuteOfDay) {
  if (!windows.length) return true;
  for (const w of windows) {
    if (w.start <= w.end) {
      if (minuteOfDay >= w.start && minuteOfDay <= w.end) return true;
    } else {
      if (minuteOfDay >= w.start || minuteOfDay <= w.end) return true;
    }
  }
  return false;
}

function buildSessions(contact, chatTrace) {
  const pts = (contact.peer_messages || []).map(p => p.ts_ms).slice().sort((a, b) => a - b);
  if (!pts.length) return [];
  const sessions = [];
  let start = pts[0], end = pts[0], count = 1;
  for (let i = 1; i < pts.length; i++) {
    if (pts[i] - end > SESSION_GAP_MS) {
      sessions.push({ start, end, peerCount: count });
      start = pts[i]; end = pts[i]; count = 1;
    } else {
      end = pts[i]; count++;
    }
  }
  sessions.push({ start, end, peerCount: count });
  // Extend each session end to include simulated reply/online tail that starts inside it
  const turns = chatTrace ? chatTrace.turns : [];
  return sessions.map((s, idx) => {
    let extEnd = s.end + 120 * 1000;
    let turnCount = 0;
    let quietCount = 0;
    for (const t of turns) {
      if (t.first_arrival_ms >= s.start - 1000 && t.first_arrival_ms <= s.end + 1000) {
        turnCount++;
        if (t.quiet_hours_clamped) quietCount++;
        if (t.online_end_ms > extEnd && (t.online_end_ms - s.end) < 3600 * 1000) {
          extEnd = t.online_end_ms + 30 * 1000;
        }
      }
    }
    const pad = Math.max(30 * 1000, (extEnd - s.start) * 0.06);
    return {
      index: idx,
      start: s.start - pad,
      end: extEnd + pad,
      rawStart: s.start,
      rawEnd: s.end,
      peerCount: s.peerCount,
      turnCount,
      quietCount
    };
  });
}

// Application state
const state = {
  chatIdx: 0,
  scenarioIdx: 0,
  sessions: [],
  sessionIdx: 0, // -1 = full span
  viewStart: TRACE.observation_start_ms,
  viewEnd: TRACE.observation_end_ms,
  hoverMs: null,
  dragMode: null,
  dragStartX: 0,
  dragCurrX: 0,
  dragOrigStart: 0,
  dragOrigEnd: 0,
  overlaySweep: true
};

const PAD_L = 54, PAD_R = 16;

const chatSelect = document.getElementById("chatSelect");
const scenarioSelect = document.getElementById("scenarioSelect");
const sessionSelect = document.getElementById("sessionSelect");
const overlaySweepCb = document.getElementById("overlaySweepCb");
const tooltipEl = document.getElementById("tooltip");

const cvMessages = document.getElementById("cvMessages");
const cvFocus = document.getElementById("cvFocus");
const cvState = document.getElementById("cvState");
const cvClf = document.getElementById("cvClf");
const cvEcdf = document.getElementById("cvEcdf");
const cvClock = document.getElementById("cvClock");
const TIMELINE_CANVASES = [cvMessages, cvFocus, cvState, cvClf];

function currentContact() { return TRACE.contacts[state.chatIdx]; }
function currentScenario() { return TRACE.scenarios[state.scenarioIdx]; }
function chatTraceFor(scenario, chatId) {
  return (scenario.chats || []).find(c => c.chat_id === chatId) || { turns: [], focus_knots: [], in_chat_intervals: [], online_intervals: [] };
}

function populateControls() {
  document.getElementById("metaLine").textContent =
    `Policies: ${TRACE.policies_path} | TZ: ${TRACE.timezone} | Seed: ${TRACE.seed} | LLM: ${TRACE.llm_latency_sec.toFixed(1)}s | Focus half-life: ${TRACE.focus_half_life_sec}s`;

  chatSelect.innerHTML = "";
  TRACE.contacts.forEach((c, i) => {
    const opt = document.createElement("option");
    opt.value = i;
    opt.textContent = `${c.display_name} (${c.chat_id}) · ${c.profile} · ${c.peer_messages.length} peer msgs`;
    chatSelect.appendChild(opt);
  });

  scenarioSelect.innerHTML = "";
  TRACE.scenarios.forEach((s, i) => {
    const opt = document.createElement("option");
    opt.value = i;
    opt.textContent = `${s.label} (${s.simulated_turns} turns, ${(s.online_duty_cycle * 100).toFixed(2)}% online)`;
    scenarioSelect.appendChild(opt);
  });
}

function rebuildSessionsAndSelectDefault() {
  const c = currentContact();
  const ct = chatTraceFor(currentScenario(), c.chat_id);
  state.sessions = buildSessions(c, ct);
  sessionSelect.innerHTML = "";
  const fullOpt = document.createElement("option");
  fullOpt.value = -1;
  fullOpt.textContent = `Full Span (${state.sessions.length} sessions)`;
  sessionSelect.appendChild(fullOpt);

  let bestIdx = 0, bestTurns = -1;
  state.sessions.forEach((s, i) => {
    const opt = document.createElement("option");
    opt.value = i;
    const durMin = Math.max(1, Math.round((s.rawEnd - s.rawStart) / 60000));
    const qFlag = s.quietCount > 0 ? ` 🌙${s.quietCount}` : "";
    opt.textContent = `#${i + 1} ${fmtLocalDateTime(s.rawStart).slice(5, 16)} · ${s.turnCount} turns · ${durMin}m${qFlag}`;
    sessionSelect.appendChild(opt);
    if (s.turnCount > bestTurns) {
      bestTurns = s.turnCount;
      bestIdx = i;
    }
  });
  if (state.sessions.length > 0) {
    selectSession(bestIdx);
  } else {
    selectSession(-1);
  }
}

function selectSession(idx) {
  state.sessionIdx = idx;
  sessionSelect.value = String(idx);
  if (idx === -1 || !state.sessions[idx]) {
    const c = currentContact();
    const ct = chatTraceFor(currentScenario(), c.chat_id);
    let lo = Infinity, hi = -Infinity;
    for (const m of c.peer_messages) { if (m.ts_ms < lo) lo = m.ts_ms; if (m.ts_ms > hi) hi = m.ts_ms; }
    for (const t of ct.turns) { if (t.online_end_ms > hi) hi = t.online_end_ms; }
    if (!isFinite(lo)) { lo = TRACE.observation_start_ms; hi = TRACE.observation_end_ms; }
    const pad = Math.max(60000, (hi - lo) * 0.02);
    state.viewStart = lo - pad;
    state.viewEnd = hi + pad;
  } else {
    const s = state.sessions[idx];
    state.viewStart = s.start;
    state.viewEnd = s.end;
  }
  renderAll();
}

function setupHiDpi(canvas) {
  const dpr = window.devicePixelRatio || 1;
  const rect = canvas.getBoundingClientRect();
  const w = Math.max(300, Math.floor(rect.width));
  const h = parseInt(canvas.getAttribute("height"), 10);
  if (canvas.width !== w * dpr || canvas.height !== h * dpr) {
    canvas.width = w * dpr;
    canvas.height = h * dpr;
  }
  const ctx = canvas.getContext("2d");
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  return { ctx, w, h };
}

function xForMs(ms, w) {
  return PAD_L + ((ms - state.viewStart) / Math.max(1, state.viewEnd - state.viewStart)) * (w - PAD_L - PAD_R);
}
function msForX(x, w) {
  return state.viewStart + ((x - PAD_L) / Math.max(1, w - PAD_L - PAD_R)) * (state.viewEnd - state.viewStart);
}

function drawQuietHours(ctx, w, h, availWindows) {
  if (!availWindows.length) return;
  const spanMs = state.viewEnd - state.viewStart;
  // Walk local minutes in coarse steps (10m when wide, 2m when zoomed)
  const stepMin = spanMs > 48 * 3600 * 1000 ? 15 : 5;
  const stepMs = stepMin * 60 * 1000;
  const firstMs = Math.floor(state.viewStart / stepMs) * stepMs;
  ctx.fillStyle = "rgba(139, 148, 158, 0.13)";
  let inQuiet = false, qStart = firstMs;
  for (let ms = firstMs; ms <= state.viewEnd + stepMs; ms += stepMs) {
    const p = localParts(ms);
    const quiet = !isAvailableMinute(availWindows, p.h * 60 + p.m);
    if (quiet && !inQuiet) { inQuiet = true; qStart = ms; }
    else if (!quiet && inQuiet) {
      inQuiet = false;
      const x1 = Math.max(PAD_L, xForMs(qStart, w));
      const x2 = Math.min(w - PAD_R, xForMs(ms, w));
      if (x2 > x1) ctx.fillRect(x1, 0, x2 - x1, h);
    }
  }
  if (inQuiet) {
    const x1 = Math.max(PAD_L, xForMs(qStart, w));
    const x2 = w - PAD_R;
    if (x2 > x1) ctx.fillRect(x1, 0, x2 - x1, h);
  }
}

function drawTimeGrid(ctx, w, h, showLabels) {
  const spanMs = state.viewEnd - state.viewStart;
  const tickCount = Math.max(4, Math.min(10, Math.floor((w - PAD_L - PAD_R) / 110)));
  ctx.strokeStyle = "#21262d";
  ctx.lineWidth = 1;
  ctx.font = "10.5px ui-monospace, SFMono-Regular, Menlo, monospace";
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "center";
  for (let i = 0; i <= tickCount; i++) {
    const ms = state.viewStart + (spanMs * i) / tickCount;
    const x = xForMs(ms, w);
    ctx.beginPath();
    ctx.moveTo(x, 0);
    ctx.lineTo(x, h);
    ctx.stroke();
    if (showLabels) {
      ctx.fillText(fmtLocalShort(ms, spanMs), x, h - 4);
    }
  }
  // Draw crosshair + drag selection
  if (state.dragMode === "zoom") {
    const x1 = Math.min(state.dragStartX, state.dragCurrX);
    const x2 = Math.max(state.dragStartX, state.dragCurrX);
    ctx.fillStyle = "rgba(88, 166, 255, 0.18)";
    ctx.fillRect(x1, 0, x2 - x1, h);
    ctx.strokeStyle = "#58a6ff";
    ctx.strokeRect(x1, 0, x2 - x1, h);
  }
  if (state.hoverMs != null && state.hoverMs >= state.viewStart && state.hoverMs <= state.viewEnd) {
    const hx = xForMs(state.hoverMs, w);
    ctx.strokeStyle = "rgba(230, 237, 243, 0.35)";
    ctx.setLineDash([3, 3]);
    ctx.beginPath();
    ctx.moveTo(hx, 0);
    ctx.lineTo(hx, h);
    ctx.stroke();
    ctx.setLineDash([]);
  }
}

function drawMessagesTrack(contact, ct, availWindows) {
  const { ctx, w, h } = setupHiDpi(cvMessages);
  ctx.clearRect(0, 0, w, h);
  drawQuietHours(ctx, w, h, availWindows);
  drawTimeGrid(ctx, w, h, false);

  const laneY = { peer: 26, sim: 62, human: 96 };
  ctx.strokeStyle = "#21262d";
  for (const y of Object.values(laneY)) {
    ctx.beginPath(); ctx.moveTo(PAD_L, y); ctx.lineTo(w - PAD_R, y); ctx.stroke();
  }
  ctx.font = "11px -apple-system, sans-serif";
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "right";
  ctx.fillText("Peer", PAD_L - 8, laneY.peer + 4);
  ctx.fillText("Sim", PAD_L - 8, laneY.sim + 4);
  ctx.fillText("Human", PAD_L - 8, laneY.human + 4);

  // Peer messages
  let visPeer = 0;
  for (const m of contact.peer_messages) {
    if (m.ts_ms < state.viewStart || m.ts_ms > state.viewEnd) continue;
    visPeer++;
    const x = xForMs(m.ts_ms, w);
    const barH = Math.min(18, 5 + Math.sqrt(m.char_len || 0) * 1.1);
    ctx.strokeStyle = "#58a6ff";
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(x, laneY.peer + 8);
    ctx.lineTo(x, laneY.peer + 8 - barH);
    ctx.stroke();
    ctx.fillStyle = "#58a6ff";
    ctx.beginPath();
    ctx.arc(x, laneY.peer + 8 - barH, 2.2, 0, Math.PI * 2);
    ctx.fill();
  }

  // Simulated turns
  let visTurns = 0;
  for (const t of ct.turns) {
    if (t.send_complete_at_ms < state.viewStart || t.first_arrival_ms > state.viewEnd) continue;
    visTurns++;
    // Burst settle bracket on peer lane
    const xFirst = xForMs(t.first_arrival_ms, w);
    const xSettle = xForMs(t.burst_settled_ms, w);
    ctx.fillStyle = "rgba(88, 166, 255, 0.22)";
    ctx.fillRect(xFirst, laneY.peer + 9, Math.max(2, xSettle - xFirst), 4);

    // Connector from last peer arrival to simulated reply
    const xLast = xForMs(t.last_arrival_ms, w);
    const xRead = xForMs(t.read_at_ms, w);
    const xReply = xForMs(t.first_reply_at_ms, w);
    ctx.strokeStyle = t.quiet_hours_clamped ? "rgba(163,113,247,0.45)" : "rgba(63,185,80,0.32)";
    ctx.lineWidth = 1.2;
    ctx.beginPath();
    ctx.moveTo(xLast, laneY.peer + 10);
    ctx.lineTo(xReply, laneY.sim);
    ctx.stroke();

    // Read marker
    ctx.fillStyle = "#39c5cf";
    ctx.beginPath();
    ctx.arc(xRead, laneY.sim - 6, 2.8, 0, Math.PI * 2);
    ctx.fill();

    // First reply marker
    ctx.fillStyle = t.quiet_hours_clamped ? "#a371f7" : "#3fb950";
    ctx.beginPath();
    ctx.arc(xReply, laneY.sim + 2, 3.6, 0, Math.PI * 2);
    ctx.fill();
  }

  // Human replies
  let visHuman = 0;
  for (const hr of contact.human_replies) {
    if (hr.reply_ts_ms < state.viewStart || hr.peer_ts_ms > state.viewEnd) continue;
    visHuman++;
    const xp = xForMs(hr.peer_ts_ms, w);
    const xr = xForMs(hr.reply_ts_ms, w);
    ctx.strokeStyle = "rgba(210, 153, 34, 0.28)";
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(xp, laneY.peer + 10);
    ctx.lineTo(xr, laneY.human);
    ctx.stroke();

    ctx.fillStyle = "#d29922";
    ctx.beginPath();
    ctx.moveTo(xr, laneY.human - 4.5);
    ctx.lineTo(xr + 4.5, laneY.human);
    ctx.lineTo(xr, laneY.human + 4.5);
    ctx.lineTo(xr - 4.5, laneY.human);
    ctx.closePath();
    ctx.fill();
  }

  document.getElementById("swimInfo").textContent =
    `Visible: ${visPeer} peer msgs · ${visTurns} sim turns · ${visHuman} human replies`;
}

function evalFocusCurve(knots, tMs) {
  if (!knots || !knots.length) return 0;
  // Binary search last knot with ts_ms <= tMs
  let lo = 0, hi = knots.length - 1, ans = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (knots[mid].ts_ms <= tMs) { ans = mid; lo = mid + 1; }
    else hi = mid - 1;
  }
  if (ans < 0) return 0;
  const k = knots[ans];
  const dt = Math.max(0, tMs - k.ts_ms);
  return k.focus_after * Math.pow(0.5, dt / HALF_LIFE_MS);
}

function drawFocusSeries(ctx, w, h, knots, color, lineWidth, drawDots) {
  if (!knots || !knots.length) return;
  const top = 12, bot = h - 14, plotH = bot - top;
  const yForF = f => bot - Math.max(0, Math.min(1, f)) * plotH;

  // Build ordered sample points: regular grid + exact pre/post knot points inside view
  const span = Math.max(1, state.viewEnd - state.viewStart);
  const steps = Math.min(600, Math.max(180, Math.floor((w - PAD_L - PAD_R) / 2)));
  const pts = [];
  for (let i = 0; i <= steps; i++) {
    const ms = state.viewStart + (span * i) / steps;
    pts.push({ ms, f: evalFocusCurve(knots, ms) });
  }
  for (const k of knots) {
    if (k.ts_ms >= state.viewStart && k.ts_ms <= state.viewEnd) {
      pts.push({ ms: k.ts_ms - 0.5, f: k.focus_before });
      pts.push({ ms: k.ts_ms, f: k.focus_after });
    }
  }
  pts.sort((a, b) => a.ms - b.ms);

  ctx.strokeStyle = color;
  ctx.lineWidth = lineWidth;
  ctx.beginPath();
  pts.forEach((p, idx) => {
    const x = xForMs(p.ms, w);
    const y = yForF(p.f);
    if (idx === 0) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  });
  ctx.stroke();

  if (drawDots) {
    for (const k of knots) {
      if (k.ts_ms < state.viewStart || k.ts_ms > state.viewEnd) continue;
      const x = xForMs(k.ts_ms, w);
      const y = yForF(k.focus_after);
      ctx.fillStyle = k.event === "outbound_send" ? "#3fb950" : (k.event === "peer_message" ? "#58a6ff" : "#d29922");
      ctx.beginPath();
      ctx.arc(x, y, 2.6, 0, Math.PI * 2);
      ctx.fill();
    }
  }
}

function drawFocusTrack(contact, ct, availWindows) {
  const { ctx, w, h } = setupHiDpi(cvFocus);
  ctx.clearRect(0, 0, w, h);
  drawQuietHours(ctx, w, h, availWindows);
  drawTimeGrid(ctx, w, h, false);

  const top = 12, bot = h - 14, plotH = bot - top;
  ctx.font = "10.5px ui-monospace, SFMono-Regular, monospace";
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "right";
  for (const level of [0.0, 0.25, 0.5, 0.75, 1.0]) {
    const y = bot - level * plotH;
    ctx.strokeStyle = level === 0 ? "#30363d" : "#1c2128";
    ctx.lineWidth = 1;
    ctx.beginPath(); ctx.moveTo(PAD_L, y); ctx.lineTo(w - PAD_R, y); ctx.stroke();
    ctx.fillText(level.toFixed(2), PAD_L - 6, y + 3.5);
  }

  const activeLabel = currentScenario().label;
  if (state.overlaySweep && TRACE.scenarios.length > 1) {
    TRACE.scenarios.forEach((sc, idx) => {
      if (sc.label === activeLabel) return;
      const otherCt = chatTraceFor(sc, contact.chat_id);
      drawFocusSeries(ctx, w, h, otherCt.focus_knots, scenarioColor(sc.label, idx) + "88", 1.3, false);
    });
  }
  drawFocusSeries(ctx, w, h, ct.focus_knots, scenarioColor(activeLabel, state.scenarioIdx), 2.1, true);

  document.getElementById("focusInfo").textContent =
    `half_life=${TRACE.focus_half_life_sec}s · active=${activeLabel}` +
    (state.overlaySweep && TRACE.scenarios.length > 1 ? " (sweep overlaid)" : "");
}

function drawStateTrack(contact, ct, availWindows) {
  const { ctx, w, h } = setupHiDpi(cvState);
  ctx.clearRect(0, 0, w, h);
  drawQuietHours(ctx, w, h, availWindows);
  drawTimeGrid(ctx, w, h, false);

  const lanes = [
    { name: "LLM", y: 18, color: "rgba(163, 113, 247, 0.75)" },
    { name: "Typing", y: 42, color: "rgba(88, 166, 255, 0.85)" },
    { name: "In-Chat", y: 66, color: "rgba(63, 185, 80, 0.75)" },
    { name: "Online", y: 90, color: "rgba(210, 153, 34, 0.65)" }
  ];
  ctx.font = "11px -apple-system, sans-serif";
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "right";
  for (const l of lanes) {
    ctx.fillText(l.name, PAD_L - 8, l.y + 4);
    ctx.strokeStyle = "#1c2128";
    ctx.beginPath(); ctx.moveTo(PAD_L, l.y); ctx.lineTo(w - PAD_R, l.y); ctx.stroke();
  }

  function bar(startMs, endMs, y, color) {
    if (endMs < state.viewStart || startMs > state.viewEnd) return;
    const x1 = Math.max(PAD_L, xForMs(startMs, w));
    const x2 = Math.min(w - PAD_R, xForMs(endMs, w));
    ctx.fillStyle = color;
    ctx.fillRect(x1, y - 6, Math.max(1.8, x2 - x1), 12);
  }

  let inChatMs = 0, onlineMs = 0;
  for (const t of ct.turns) {
    bar(t.turn_start_ms, t.llm_done_at_ms, lanes[0].y, lanes[0].color);
    bar(t.typing_start_at_ms, t.send_complete_at_ms, lanes[1].y, lanes[1].color);
    bar(t.send_complete_at_ms, t.viewport_open_until_ms, lanes[2].y, lanes[2].color);
    bar(t.viewport_open_until_ms, t.online_end_ms, lanes[3].y, lanes[3].color);

    const icS = Math.max(state.viewStart, t.send_complete_at_ms);
    const icE = Math.min(state.viewEnd, t.viewport_open_until_ms);
    if (icE > icS) inChatMs += (icE - icS);
    const onS = Math.max(state.viewStart, t.online_start_ms);
    const onE = Math.min(state.viewEnd, t.online_end_ms);
    if (onE > onS) onlineMs += (onE - onS);
  }

  const visSpan = Math.max(1, state.viewEnd - state.viewStart);
  document.getElementById("stateInfo").textContent =
    `Window in-chat: ${((inChatMs / visSpan) * 100).toFixed(1)}% · Window online: ${((onlineMs / visSpan) * 100).toFixed(1)}%`;
}

function drawClassifierTrack(contact, ct, availWindows) {
  const { ctx, w, h } = setupHiDpi(cvClf);
  ctx.clearRect(0, 0, w, h);
  drawQuietHours(ctx, w, h, availWindows);
  drawTimeGrid(ctx, w, h, true);

  const top = 12, bot = h - 20, plotH = bot - top;
  const yForV = v => bot - Math.max(0, Math.min(1, v)) * plotH;
  ctx.font = "10px ui-monospace, SFMono-Regular, monospace";
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "right";
  for (const lvl of [0.0, 0.5, 1.0]) {
    const y = yForV(lvl);
    ctx.strokeStyle = "#1c2128";
    ctx.beginPath(); ctx.moveTo(PAD_L, y); ctx.lineTo(w - PAD_R, y); ctx.stroke();
    ctx.fillText(lvl.toFixed(1), PAD_L - 6, y + 3);
  }

  let lowC = 0, normC = 0, highC = 0;
  // Patience line
  ctx.strokeStyle = "#d29922";
  ctx.lineWidth = 1.6;
  ctx.beginPath();
  let started = false;
  for (const t of ct.turns) {
    if (t.send_complete_at_ms < state.viewStart || t.send_complete_at_ms > state.viewEnd) continue;
    const x = xForMs(t.send_complete_at_ms, w);
    const y = yForV(t.patience_value);
    if (!started) { ctx.moveTo(x, y); started = true; }
    else ctx.lineTo(x, y);
  }
  ctx.stroke();

  // Dwell stems + patience dots
  for (const t of ct.turns) {
    if (t.send_complete_at_ms < state.viewStart || t.send_complete_at_ms > state.viewEnd) continue;
    if (t.dwell_level === "low") lowC++;
    else if (t.dwell_level === "high") highC++;
    else normC++;

    const x = xForMs(t.send_complete_at_ms, w);
    const yd = yForV(t.dwell_boost);
    const color = t.dwell_level === "high" ? "#3fb950" : (t.dwell_level === "low" ? "#f778ba" : "#39c5cf");
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(x, bot);
    ctx.lineTo(x, yd);
    ctx.stroke();
    ctx.fillStyle = color;
    ctx.beginPath();
    ctx.arc(x, yd, 3, 0, Math.PI * 2);
    ctx.fill();

    // Patience dot
    const yp = yForV(t.patience_value);
    ctx.fillStyle = "#d29922";
    ctx.beginPath();
    ctx.arc(x, yp, 2.3, 0, Math.PI * 2);
    ctx.fill();
  }

  document.getElementById("clfInfo").textContent =
    `Dwell stems (L=${lowC}, N=${normC}, H=${highC}) · Amber line = patience (${TRACE.default_patience.toFixed(2)} default)`;
}

function drawEcdf(contact) {
  const { ctx, w, h } = setupHiDpi(cvEcdf);
  ctx.clearRect(0, 0, w, h);
  const pl = 44, pr = 16, pt = 14, pb = 28;
  const pw = w - pl - pr, ph = h - pt - pb;

  const minLog = Math.log10(0.8);
  const maxLog = Math.log10(10000);
  const xForSec = s => pl + ((Math.log10(Math.max(0.8, Math.min(10000, s))) - minLog) / (maxLog - minLog)) * pw;
  const yForP = p => pt + (1 - p) * ph;

  // Grid
  ctx.font = "10.5px ui-monospace, SFMono-Regular, monospace";
  ctx.fillStyle = "#8b949e";
  const ticks = [1, 3, 10, 30, 60, 300, 1800, 7200];
  const labels = ["1s", "3s", "10s", "30s", "1m", "5m", "30m", "2h"];
  ticks.forEach((sec, i) => {
    const x = xForSec(sec);
    ctx.strokeStyle = "#21262d";
    ctx.beginPath(); ctx.moveTo(x, pt); ctx.lineTo(x, pt + ph); ctx.stroke();
    ctx.textAlign = "center";
    ctx.fillText(labels[i], x, h - 8);
  });
  for (const p of [0.1, 0.5, 0.9, 1.0]) {
    const y = yForP(p);
    ctx.strokeStyle = p === 0.5 || p === 0.9 ? "#30363d" : "#1c2128";
    ctx.setLineDash(p === 0.5 || p === 0.9 ? [3, 3] : []);
    ctx.beginPath(); ctx.moveTo(pl, y); ctx.lineTo(pl + pw, y); ctx.stroke();
    ctx.setLineDash([]);
    ctx.textAlign = "right";
    ctx.fillText(`p${Math.round(p * 100)}`, pl - 6, y + 3.5);
  }

  function plotCurve(vals, color, width, dash) {
    if (!vals.length) return;
    const s = vals.slice().sort((a, b) => a - b);
    ctx.strokeStyle = color;
    ctx.lineWidth = width;
    ctx.setLineDash(dash || []);
    ctx.beginPath();
    s.forEach((v, idx) => {
      const x = xForSec(v);
      const y = yForP((idx + 1) / s.length);
      if (idx === 0) ctx.moveTo(x, yForP(0));
      ctx.lineTo(x, y);
    });
    ctx.stroke();
    ctx.setLineDash([]);
  }

  const leg = document.getElementById("ecdfLegend");
  leg.innerHTML = "";
  TRACE.scenarios.forEach((sc, idx) => {
    const ct = chatTraceFor(sc, contact.chat_id);
    const vals = ct.turns.map(t => t.time_to_first_reply_sec);
    const col = scenarioColor(sc.label, idx);
    const isSel = sc.label === currentScenario().label;
    plotCurve(vals, col, isSel ? 2.4 : 1.5, isSel ? [] : [4, 3]);
    leg.innerHTML += `<span class="leg-item"><span class="swatch" style="background:${col}"></span>${sc.label}</span>`;
  });
  const humanVals = contact.human_replies.map(r => r.delay_sec);
  plotCurve(humanVals, "#d29922", 2.5, []);
  leg.innerHTML += `<span class="leg-item"><span class="swatch" style="background:#d29922"></span>Human (n=${humanVals.length})</span>`;
}

function drawClock(contact, ct, availWindows) {
  const { ctx, w, h } = setupHiDpi(cvClock);
  ctx.clearRect(0, 0, w, h);
  const pl = 38, pr = 14, pt = 14, pb = 28;
  const pw = w - pl - pr, ph = h - pt - pb;

  const simH = new Array(24).fill(0);
  const humH = new Array(24).fill(0);
  for (const t of ct.turns) simH[localParts(t.first_reply_at_ms).h]++;
  for (const r of contact.human_replies) humH[localParts(r.reply_ts_ms).h]++;
  const maxV = Math.max(1, ...simH, ...humH);

  const colW = pw / 24;
  ctx.font = "10px ui-monospace, SFMono-Regular, monospace";
  for (let hr = 0; hr < 24; hr++) {
    const x = pl + hr * colW;
    if (!isAvailableMinute(availWindows, hr * 60 + 30)) {
      ctx.fillStyle = "rgba(139, 148, 158, 0.14)";
      ctx.fillRect(x, pt, colW, ph);
    }
    const bw = Math.max(2, colW * 0.38);
    const sh = (simH[hr] / maxV) * ph;
    const hh = (humH[hr] / maxV) * ph;
    ctx.fillStyle = "#3fb950";
    ctx.fillRect(x + colW * 0.1, pt + ph - sh, bw, sh);
    ctx.fillStyle = "#d29922";
    ctx.fillRect(x + colW * 0.52, pt + ph - hh, bw, hh);

    if (hr % 2 === 0) {
      ctx.fillStyle = "#8b949e";
      ctx.textAlign = "center";
      ctx.fillText(pad2(hr), x + colW / 2, h - 8);
    }
  }
  ctx.fillStyle = "#8b949e";
  ctx.textAlign = "right";
  ctx.fillText(String(maxV), pl - 5, pt + 9);
  ctx.fillText(String(Math.round(maxV / 2)), pl - 5, pt + ph / 2 + 4);
  ctx.fillText("0", pl - 5, pt + ph + 3);
}

function renderKpisAndRegimes(contact, ct) {
  const simReply = ct.turns.map(t => t.time_to_first_reply_sec);
  const simRead = ct.turns.map(t => t.time_to_read_sec);
  const simDwell = ct.turns.map(t => t.hold_in_chat_sec);
  const humReply = contact.human_replies.map(r => r.delay_sec);
  const quietCount = ct.turns.filter(t => t.quiet_hours_clamped).length;
  const earlyReadCount = ct.turns.filter(t => t.early_read).length;

  const kpis = [
    {
      label: "Sim Reply (p10 / p50 / p90)",
      val: fmtQ(simReply) + "s",
      sub: `${ct.turns.length} turns · ${currentScenario().label}`
    },
    {
      label: "Human Reply (p10 / p50 / p90)",
      val: fmtQ(humReply) + "s",
      sub: `${humReply.length} authentic reply pairs`
    },
    {
      label: "Time-to-Read (p50 / p90)",
      val: simRead.length ? `${quantile(simRead,0.5).toFixed(1)}s / ${quantile(simRead,0.9).toFixed(1)}s` : "-",
      sub: `early_read=${contact.early_read_before_llm} (${earlyReadCount}/${ct.turns.length})`
    },
    {
      label: "In-Chat Dwell (p50 / p90)",
      val: simDwell.length ? `${quantile(simDwell,0.5).toFixed(1)}s / ${quantile(simDwell,0.9).toFixed(1)}s` : "-",
      sub: `Availability: ${(contact.availability_windows || []).join(", ")}`
    },
    {
      label: "Quiet Clamped & Online Duty",
      val: `${quietCount} clamped · ${(currentScenario().online_duty_cycle * 100).toFixed(2)}%`,
      sub: `Global duty cycle across all simulated chats`
    }
  ];

  const grid = document.getElementById("kpiGrid");
  grid.innerHTML = kpis.map(k =>
    `<div class="kpi"><div class="label">${k.label}</div><div class="val">${k.val}</div><div class="sub">${k.sub}</div></div>`
  ).join("");

  const order = ["in_chat", "warm", "cold", "quiet_clamped"];
  const groups = Object.fromEntries(order.map(r => [r, []]));
  for (const t of ct.turns) {
    (groups[t.regime] || (groups[t.regime] = [])).push(t);
  }
  const tbody = document.getElementById("regimeBody");
  tbody.innerHTML = "";
  const total = Math.max(1, ct.turns.length);
  for (const reg of order) {
    const list = groups[reg] || [];
    const rRead = list.map(t => t.time_to_read_sec);
    const rRep = list.map(t => t.time_to_first_reply_sec);
    const rDw = list.map(t => t.hold_in_chat_sec);
    const meanPre = list.length ? (list.reduce((a, t) => a + t.focus_before_settle, 0) / list.length).toFixed(2) : "-";
    const meanPost = list.length ? (list.reduce((a, t) => a + t.focus_after_send, 0) / list.length).toFixed(2) : "-";
    const tr = document.createElement("tr");
    tr.innerHTML = `
      <td><span class="badge b-${reg}">${reg}</span></td>
      <td>${list.length}</td>
      <td>${((list.length / total) * 100).toFixed(1)}%</td>
      <td>${fmtQ(rRead)}</td>
      <td>${fmtQ(rRep)}</td>
      <td>${fmtQ(rDw)}</td>
      <td>${meanPre} → ${meanPost}</td>`;
    tbody.appendChild(tr);
  }
  document.getElementById("regimeMeta").textContent =
    `${contact.display_name} (${contact.chat_id}) · ${currentScenario().label}`;
}

function renderAll() {
  const c = currentContact();
  const ct = chatTraceFor(currentScenario(), c.chat_id);
  const avail = parseAvailWindows(c.availability_windows);

  document.getElementById("windowLine").textContent =
    `View: ${fmtLocalDateTime(state.viewStart)} → ${fmtLocalDateTime(state.viewEnd)} (${fmtDur((state.viewEnd - state.viewStart) / 1000)})`;

  renderKpisAndRegimes(c, ct);
  drawMessagesTrack(c, ct, avail);
  drawFocusTrack(c, ct, avail);
  drawStateTrack(c, ct, avail);
  drawClassifierTrack(c, ct, avail);
  drawEcdf(c);
  drawClock(c, ct, avail);
}

function findNearestTurn(ct, ms) {
  let best = null, bestDist = Infinity;
  const maxDist = (state.viewEnd - state.viewStart) * 0.04;
  for (const t of ct.turns) {
    const center = (t.first_arrival_ms + t.send_complete_at_ms) / 2;
    const d = Math.min(
      Math.abs(ms - t.first_arrival_ms),
      Math.abs(ms - t.first_reply_at_ms),
      Math.abs(ms - t.send_complete_at_ms),
      Math.abs(ms - center)
    );
    if (d < bestDist && d <= maxDist) {
      bestDist = d;
      best = t;
    }
  }
  return best;
}

function updateTooltip(ev, canvas) {
  const rect = canvas.getBoundingClientRect();
  const x = ev.clientX - rect.left;
  if (x < PAD_L || x > rect.width - PAD_R) {
    state.hoverMs = null;
    tooltipEl.style.display = "none";
    renderAll();
    return;
  }
  const ms = msForX(x, rect.width);
  state.hoverMs = ms;
  const c = currentContact();
  const ct = chatTraceFor(currentScenario(), c.chat_id);
  const fNow = evalFocusCurve(ct.focus_knots, ms);
  const t = findNearestTurn(ct, ms);

  let text = `Time: ${fmtLocalDateTime(ms)} (${TRACE.timezone})\nfocus(t): ${fNow.toFixed(3)}`;
  if (t) {
    text += `\n--- Turn #${t.turn_index} [${t.regime}] ---`
      + `\nBurst: ${t.burst_msg_count} msg(s), ${t.unread_chars} chars → ${t.outgoing_bubble_count} bubble(s)`
      + `\nPickup delay: ${fmtDur(t.pickup_delay_sec)} (in_chat=${t.daemon_in_chat_at_settle}, quiet=${t.quiet_hours_clamped})`
      + `\nTime-to-read: ${fmtDur(t.time_to_read_sec)} (early_read=${t.early_read})`
      + `\nTime-to-first-reply: ${fmtDur(t.time_to_first_reply_sec)}`
      + `\nFocus: pre=${t.focus_before_settle.toFixed(2)} → settle=${t.focus_at_settle.toFixed(2)} → send=${t.focus_after_send.toFixed(2)}`
      + `\nClassifier: dwell=${t.dwell_level} (+${t.dwell_boost.toFixed(2)}) · patience=${t.patience_level} (${t.patience_value.toFixed(2)})`
      + `\nHold in-chat: ${fmtDur(t.hold_in_chat_sec)} · Offline linger: ${fmtDur(t.offline_delay_sec)}`;
  }
  tooltipEl.textContent = text;
  tooltipEl.style.display = "block";
  const tx = Math.min(window.innerWidth - 380, ev.clientX + 14);
  const ty = Math.min(window.innerHeight - 220, ev.clientY + 14);
  tooltipEl.style.left = Math.max(8, tx) + "px";
  tooltipEl.style.top = Math.max(8, ty) + "px";
  renderAll();
}

for (const cv of TIMELINE_CANVASES) {
  cv.addEventListener("mousemove", ev => {
    const rect = cv.getBoundingClientRect();
    const x = ev.clientX - rect.left;
    if (state.dragMode === "zoom") {
      state.dragCurrX = Math.max(PAD_L, Math.min(rect.width - PAD_R, x));
      renderAll();
      return;
    }
    if (state.dragMode === "pan") {
      const dx = x - state.dragStartX;
      const span = state.dragOrigEnd - state.dragOrigStart;
      const dMs = -(dx / Math.max(1, rect.width - PAD_L - PAD_R)) * span;
      state.viewStart = state.dragOrigStart + dMs;
      state.viewEnd = state.dragOrigEnd + dMs;
      renderAll();
      return;
    }
    updateTooltip(ev, cv);
  });
  cv.addEventListener("mouseleave", () => {
    if (!state.dragMode) {
      state.hoverMs = null;
      tooltipEl.style.display = "none";
      renderAll();
    }
  });
  cv.addEventListener("mousedown", ev => {
    const rect = cv.getBoundingClientRect();
    const x = Math.max(PAD_L, Math.min(rect.width - PAD_R, ev.clientX - rect.left));
    state.dragStartX = x;
    state.dragCurrX = x;
    state.dragOrigStart = state.viewStart;
    state.dragOrigEnd = state.viewEnd;
    state.dragMode = (ev.shiftKey || ev.button === 1) ? "pan" : "zoom";
    tooltipEl.style.display = "none";
  });
  cv.addEventListener("dblclick", () => selectSession(state.sessionIdx));
  cv.addEventListener("wheel", ev => {
    ev.preventDefault();
    const rect = cv.getBoundingClientRect();
    const x = Math.max(PAD_L, Math.min(rect.width - PAD_R, ev.clientX - rect.left));
    const pivot = msForX(x, rect.width);
    const factor = ev.deltaY > 0 ? 1.35 : 1 / 1.35;
    const minSpan = 10 * 1000;
    const maxSpan = Math.max(3600 * 1000, (TRACE.observation_end_ms - TRACE.observation_start_ms) * 1.15);
    const curSpan = state.viewEnd - state.viewStart;
    const nextSpan = Math.max(minSpan, Math.min(maxSpan, curSpan * factor));
    const ratio = (pivot - state.viewStart) / Math.max(1, curSpan);
    state.viewStart = pivot - ratio * nextSpan;
    state.viewEnd = state.viewStart + nextSpan;
    renderAll();
  }, { passive: false });
}

window.addEventListener("mouseup", () => {
  if (state.dragMode === "zoom") {
    const rect = cvFocus.getBoundingClientRect();
    const x1 = Math.min(state.dragStartX, state.dragCurrX);
    const x2 = Math.max(state.dragStartX, state.dragCurrX);
    if (x2 - x1 > 8) {
      const s = msForX(x1, rect.width);
      const e = msForX(x2, rect.width);
      if (e - s >= 5000) {
        state.viewStart = s;
        state.viewEnd = e;
      }
    }
  }
  state.dragMode = null;
  renderAll();
});

chatSelect.addEventListener("change", () => {
  state.chatIdx = parseInt(chatSelect.value, 10);
  rebuildSessionsAndSelectDefault();
});
scenarioSelect.addEventListener("change", () => {
  state.scenarioIdx = parseInt(scenarioSelect.value, 10);
  renderAll();
});
sessionSelect.addEventListener("change", () => {
  selectSession(parseInt(sessionSelect.value, 10));
});
document.getElementById("prevSessionBtn").addEventListener("click", () => {
  if (!state.sessions.length) return;
  const next = state.sessionIdx <= 0 ? state.sessions.length - 1 : state.sessionIdx - 1;
  selectSession(next);
});
document.getElementById("nextSessionBtn").addEventListener("click", () => {
  if (!state.sessions.length) return;
  const next = state.sessionIdx < 0 || state.sessionIdx >= state.sessions.length - 1 ? 0 : state.sessionIdx + 1;
  selectSession(next);
});
document.getElementById("fullSpanBtn").addEventListener("click", () => selectSession(-1));
document.getElementById("resetZoomBtn").addEventListener("click", () => selectSession(state.sessionIdx));
overlaySweepCb.addEventListener("change", () => {
  state.overlaySweep = overlaySweepCb.checked;
  renderAll();
});
window.addEventListener("resize", renderAll);

populateControls();
if (TRACE.contacts.length > 0) {
  rebuildSessionsAndSelectDefault();
}
</script>
</body>
</html>
"""


def render_html(trace: dict[str, Any], out_path: Path, session_gap_min: int) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    # Escape closing script tags defensively when embedding JSON in <script>.
    safe_json = json.dumps(trace, ensure_ascii=False).replace("</", "<\\/")
    page = HTML_TEMPLATE.replace("__TRACE_JSON__", safe_json).replace(
        "__SESSION_GAP_MS__", str(max(1, session_gap_min) * 60 * 1000)
    )
    out_path.write_text(page, encoding="utf-8")


def _eval_focus_at(knots: list[dict[str, Any]], ts_ms: float, half_life_ms: float) -> float:
    last = None
    for k in knots:
        if k["ts_ms"] <= ts_ms:
            last = k
        else:
            break
    if last is None:
        return 0.0
    dt = max(0.0, ts_ms - last["ts_ms"])
    return float(last["focus_after"]) * (0.5 ** (dt / max(1.0, half_life_ms)))


def render_matplotlib_pngs(trace: dict[str, Any], png_dir: Path, session_gap_min: int) -> list[Path]:
    try:
        import matplotlib  # type: ignore

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt  # type: ignore
    except ImportError:
        print(
            "Note: matplotlib is not installed; skipping PNG export. "
            "Install matplotlib (e.g. `pip install matplotlib`) to enable --png-dir.",
            file=sys.stderr,
        )
        return []

    png_dir.mkdir(parents=True, exist_ok=True)
    written: list[Path] = []
    half_life_ms = max(1.0, float(trace.get("focus_half_life_sec", 240.0)) * 1000.0)
    gap_ms = max(1, session_gap_min) * 60 * 1000

    # 1. Pooled log-scale ECDF across scenarios vs human
    fig, ax = plt.subplots(figsize=(9, 4.8), dpi=140)
    for sc in trace.get("scenarios", []):
        vals = sorted(
            t["time_to_first_reply_sec"]
            for ch in sc.get("chats", [])
            for t in ch.get("turns", [])
        )
        if vals:
            ys = [(i + 1) / len(vals) for i in range(len(vals))]
            ax.step(vals, ys, where="post", label=f"Sim [{sc['label']}] (n={len(vals)})")
    human_vals = sorted(
        r["delay_sec"]
        for c in trace.get("contacts", [])
        for r in c.get("human_replies", [])
    )
    if human_vals:
        ys = [(i + 1) / len(human_vals) for i in range(len(human_vals))]
        ax.step(human_vals, ys, where="post", linewidth=2.2, color="#d29922", label=f"Human (n={len(human_vals)})")
    ax.set_xscale("log")
    ax.set_xlim(0.8, 10000)
    ax.set_ylim(0, 1.02)
    ax.set_xlabel("Time-to-First-Reply (seconds, log scale)")
    ax.set_ylabel("Cumulative Fraction")
    ax.set_title("Envoy Pacing Sweep vs. Human Reply Latency ECDF")
    ax.grid(True, which="both", alpha=0.25)
    ax.legend(loc="lower right")
    ecdf_path = png_dir / "ecdf_reply_latency.png"
    fig.tight_layout()
    fig.savefig(ecdf_path)
    plt.close(fig)
    written.append(ecdf_path)

    # 2. Densest session multi-track figure per chat (baseline scenario)
    scenarios = trace.get("scenarios", [])
    if not scenarios:
        return written
    base_sc = scenarios[0]
    for contact in trace.get("contacts", []):
        chat_id = contact["chat_id"]
        ch = next((c for c in base_sc.get("chats", []) if c["chat_id"] == chat_id), None)
        if not ch or not ch.get("turns"):
            continue
        peer_ts = sorted(p["ts_ms"] for p in contact.get("peer_messages", []))
        if not peer_ts:
            continue
        sessions: list[tuple[int, int]] = []
        s_start = peer_ts[0]
        s_end = peer_ts[0]
        for ts in peer_ts[1:]:
            if ts - s_end > gap_ms:
                sessions.append((s_start, s_end))
                s_start = ts
            s_end = ts
        sessions.append((s_start, s_end))
        best = max(
            sessions,
            key=lambda s: sum(1 for t in ch["turns"] if s[0] <= t["first_arrival_ms"] <= s[1]),
        )
        t0 = best[0] - 30_000
        t1 = best[1] + 180_000

        fig, axes = plt.subplots(4, 1, figsize=(11, 8.5), sharex=True, dpi=140)
        to_min = lambda ms: (ms - t0) / 60_000.0

        # Track 1: Messages
        ax0 = axes[0]
        p_in = [to_min(p["ts_ms"]) for p in contact["peer_messages"] if t0 <= p["ts_ms"] <= t1]
        ax0.scatter(p_in, [2] * len(p_in), s=18, label="Peer msg")
        t_in = [t for t in ch["turns"] if t0 <= t["first_arrival_ms"] <= t1]
        ax0.scatter([to_min(t["read_at_ms"]) for t in t_in], [1.15] * len(t_in), s=18, color="#39c5cf", label="Read")
        ax0.scatter([to_min(t["first_reply_at_ms"]) for t in t_in], [0.85] * len(t_in), s=22, color="#3fb950", label="Sim reply")
        h_in = [to_min(r["reply_ts_ms"]) for r in contact["human_replies"] if t0 <= r["reply_ts_ms"] <= t1]
        ax0.scatter(h_in, [0] * len(h_in), s=24, marker="D", color="#d29922", label="Human reply")
        ax0.set_yticks([0, 1, 2])
        ax0.set_yticklabels(["Human", "Sim", "Peer"])
        ax0.set_title(f"Chat {chat_id} ({contact['display_name']}, {contact['profile']}) — Densest Session")
        ax0.legend(loc="upper right", ncol=4, fontsize=8)
        ax0.grid(True, alpha=0.25)

        # Track 2: Focus(t)
        ax1 = axes[1]
        knots = ch["focus_knots"]
        xs = [t0 + (t1 - t0) * i / 400.0 for i in range(401)]
        for k in knots:
            if t0 <= k["ts_ms"] <= t1:
                xs.extend([k["ts_ms"] - 0.5, k["ts_ms"]])
        xs = sorted(set(xs))
        ys = [_eval_focus_at(knots, x, half_life_ms) for x in xs]
        ax1.plot([to_min(x) for x in xs], ys, color="#58a6ff", linewidth=1.8)
        ax1.set_ylim(-0.02, 1.05)
        ax1.set_ylabel("focus(t)")
        ax1.grid(True, alpha=0.25)

        # Track 3: Presence & viewport states
        ax2 = axes[2]
        for t in t_in:
            ax2.broken_barh([(to_min(t["turn_start_ms"]), max(0.02, (t["llm_done_at_ms"] - t["turn_start_ms"]) / 60_000.0))], (2.6, 0.7), facecolors="#a371f7")
            ax2.broken_barh([(to_min(t["typing_start_at_ms"]), max(0.02, (t["send_complete_at_ms"] - t["typing_start_at_ms"]) / 60_000.0))], (1.7, 0.7), facecolors="#58a6ff")
            ax2.broken_barh([(to_min(t["send_complete_at_ms"]), max(0.02, (t["viewport_open_until_ms"] - t["send_complete_at_ms"]) / 60_000.0))], (0.8, 0.7), facecolors="#3fb950")
            ax2.broken_barh([(to_min(t["viewport_open_until_ms"]), max(0.02, (t["online_end_ms"] - t["viewport_open_until_ms"]) / 60_000.0))], (-0.1, 0.7), facecolors="#d29922")
        ax2.set_yticks([0.25, 1.15, 2.05, 2.95])
        ax2.set_yticklabels(["Online", "In-Chat", "Typing", "LLM"])
        ax2.grid(True, alpha=0.25)

        # Track 4: Dwell & Patience
        ax3 = axes[3]
        if t_in:
            tx = [to_min(t["send_complete_at_ms"]) for t in t_in]
            ax3.vlines(tx, 0, [t["dwell_boost"] for t in t_in], colors="#39c5cf", linewidth=2, label="Dwell boost")
            ax3.plot(tx, [t["patience_value"] for t in t_in], marker="o", markersize=3.5, color="#d29922", label="Patience")
        ax3.set_ylim(-0.02, 1.05)
        ax3.set_ylabel("Dwell / Patience")
        ax3.set_xlabel("Minutes from session start")
        ax3.legend(loc="upper right", fontsize=8)
        ax3.grid(True, alpha=0.25)

        chat_png = png_dir / f"chat_{chat_id}_densest_session.png"
        fig.tight_layout()
        fig.savefig(chat_png)
        plt.close(fig)
        written.append(chat_png)

    return written


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate interactive HTML dashboard (and optional matplotlib PNGs) from PacingSimulatorCli --trace-out JSON."
    )
    parser.add_argument("trace_json", type=Path, help="Path to JSON file produced by PacingSimulatorCli --trace-out")
    parser.add_argument("--html", type=Path, default=None, help="Output path for self-contained HTML dashboard")
    parser.add_argument("--png-dir", type=Path, default=None, help="Optional directory for matplotlib PNG exports")
    parser.add_argument(
        "--session-gap-min",
        type=int,
        default=30,
        help="Inactivity gap (minutes) used to segment conversation sessions (default: 30)",
    )
    args = parser.parse_args(argv)

    if not args.trace_json.is_file():
        print(f"Error: trace file not found: {args.trace_json}", file=sys.stderr)
        return 2

    trace = json.loads(args.trace_json.read_text(encoding="utf-8"))
    html_path = args.html
    if html_path is None and args.png_dir is None:
        html_path = args.trace_json.with_suffix(".html")

    if html_path is not None:
        render_html(trace, html_path, args.session_gap_min)
        print(f"Wrote interactive dashboard: {html_path}")

    if args.png_dir is not None:
        pngs = render_matplotlib_pngs(trace, args.png_dir, args.session_gap_min)
        for p in pngs:
            print(f"Wrote PNG: {p}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
