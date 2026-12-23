/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */

// The Vidocq dev console page. It polls api/snapshot, one complete document per poll, and draws it: the startup
// report first, then one tab per panel, the console's own JVM panel last.
//
// - Every string of the snapshot is panel or report text, which the page does not trust: it reaches the page through
//   textContent, a text node or an attribute value, never as markup. Charts are SVG elements built one by one.
// - One request in flight at most, every console.pollMillis; none while the tab is hidden or the page is paused. A
//   poll that fails greys the last data under "reloading…" and retries every second for a minute, then every five.
// - The history of each value, 300 points, is the SERVER's: it keeps ticking while this tab is hidden, and a poll
//   asks for what this page is missing with ?since=<its newest point>. That is why a tab that comes back after three
//   minutes away draws a complete curve instead of a hole. The page forgets it all when console.boot changes — a new
//   boot, a dev reload included — and then asks for the whole ring again. Time is the server's, never this browser's.
// - localStorage keeps the selected panel, the pause and each panel's open sub-tab, nothing else, and may refuse all.
// - In a dev launch, a panel's actions are buttons. Each sends one same-origin POST, application/json, with the
//   token its own document carries (<meta name="vidocq-console-token">, never the snapshot); a confirmation is asked
//   inline, never with a blocking dialog. The page shows the line the action returned, or the class of what it threw.
//   On a console open to the network (console.actionAccess "secret"), the document carries no token: a banner asks
//   once for the value of vidocq.devconsole.secret, which the page keeps in memory only and sends instead; "off" says
//   the actions are off.
// - An action's json argument is a form generated from its JSON Schema when formShape accepts the schema (scalars,
//   and objects of scalars one level down), the code editor of editor.js otherwise, with a "JSON" switch to that
//   editor that keeps the values. The editor colours, checks and completes the JSON against the same schema. A
//   structured answer shows its body, through the JSON viewer (jsonViewer) when it is JSON, and its details folded
//   under "Exchange", through it too. A cell of a sample table column named "replay" that reads as "<action id>
//   <JSON object>" of an action of that panel is a button that fills its form: nothing is sent until the user
//   submits. Any other cell of such a column stays text. A replay's "$shape" member, an object by argument name,
//   turns a text field into the field that fits the value it fills (valueField in editor-core.js): a true/false or
//   allowed-values list, a number field, a text with a hint; a "***" value fills an empty field.
// - A cell of a sample table column named "edit" (readEdit in editor-core.js) is an Edit button: it turns the cell of
//   its row that the edit names into a field of the value's shape, with a tick and a cross. The tick or Enter sends
//   the cell's action with its arguments, the edited one as typed, through the same POST as a form; a refusal shows
//   under the field, which stays open. The cross or Escape puts the cell back and sends nothing. One edit is open at a
//   time, and a poll keeps it and its text. A changed row gets a reset button, sent at once. The actions the rows
//   reach leave the panel's bar: the one a row edits with folds into one line, for a row the table does not have.
// - A panel whose actions have groups gets sub-tabs: Monitoring, with everything else the panel shows, then one per
//   group, in order of first appearance, which picks one action in a combo and shows its form, its last result apart
//   and the rows of the panel's replay tables that name one of the group's actions. The page keeps, per panel, the
//   open sub-tab, the action picked in each group and the last result of each action (panelState).
// - A panel with a "selector" and a sample of groups gets a dropdown of the group names above its sub-tabs: Monitoring
//   shows the chosen group alone, and a form leaves the selector's argument out and sends the choice in its place. A
//   replay naming one of the choices switches the dropdown to it. The choice is kept per panel (CHOICE_KEY).
// - A text/csv answer is shown as text with a Download button, which saves it in the browser, no request sent. A
//   textarea of a form whose schema says "contentMediaType": "text/csv" gets Choose file, which reads a local file of
//   60 KiB at most into it; nothing is sent until the form is.
// - A string property of "contentMediaType": "text/x-query" is the query editor: its vocabulary is the panel's
//   language its "x-language" names, fetched once per boot from api/language (a GET, no token) and shared by every
//   editor waiting for it. A property of "x-parameters-of": "<query property>" is a JSON editor whose schema is that
//   query's parameters, computed again as the query is typed; both send their text as typed.
// - An application/x-rows+json answer is a table of rows (rowsBody): a header per column, its type dimmed under its
//   name, NULL dimmed, a long value cut; Table / JSON switches to the JSON viewer of the same body, Copy as CSV copies
//   the rows. A cell of a column named "replay" is a button named after the action it fills. A body of another shape
//   is shown as any other JSON. A body whose menu names an action of the panel gets a box to tick on each row and a
//   right-click menu, also opened by the "N selected" button, whose entries fill that action's form with the ticked
//   rows' values (menuArguments in editor-core.js); nothing is sent until the user submits, as for a replay.
// - An application/x-graph+json answer is a graph (graphBody): boxes and lines laid out by editor-core.js, in an SVG
//   that scrolls inside the result; a click on a box lists its facts beside the drawing. Graph / JSON switches to the
//   JSON viewer of the same body. A body of another shape is shown as any other JSON.

import { createEditor, jsonLanguage, queryLanguage, readRows, rowsCsv, FORMAT_EXAMPLES } from "./editor.js";
import { selectorOf, choicesOf, pickChoice, formArguments, takesChoice, offersChoice, replayChoice }
  from "./editor.js";
import { readGraph, graphLayout, menuArguments } from "./editor.js";
import { downloadOf, downloadName } from "./editor.js";
import { replayField } from "./editor.js";
import { numericColumns } from "./editor.js";
import { EDIT_COLUMN, readEdit, editField, editBody, undoCall, editIdentity, keptEdit, editKey, rowActions }
  from "./editor.js";
import { actionOutcome } from "./editor.js";

const HISTORY_POINTS = 300;          // five minutes at one poll per second
const WINDOW_MILLIS = 300_000;       // what a chart shows: the last five minutes
const FAST_RETRY_MILLIS = 1000;
const SLOW_RETRY_MILLIS = 5000;
const FAST_RETRY_FOR_MILLIS = 60_000;
const REQUEST_TIMEOUT_MILLIS = 10_000;
const SVG = "http://www.w3.org/2000/svg";
const PANEL_KEY = "vidocq.devconsole.panel";
const PAUSED_KEY = "vidocq.devconsole.paused";
/** Prefix of the key, by panel id, of a panel's open sub-tab. */
const SUBTAB_KEY = "vidocq.devconsole.subtab.";
/** The choice of a panel that offers one above its sub-tabs, by panel id. */
const CHOICE_KEY = "vidocq.devconsole.choice.";
/** The id of a panel's Monitoring sub-tab: a group title is never blank, so no group has it. */
const MONITORING = "";
const STARTUP = "startup";
/** The sections the core writes, by id, with the title the page gives them. */
const CORE_SECTIONS = new Map([["launch", "Launch"], ["vidocq", "Vidocq"], ["phases", "Phases"], ["layer", "Layer"],
  ["configuration", "Configuration"], ["extensions", "Extensions"]]);
/** The core sections whose headline only repeats their rows. */
const HEADLINE_REPEATS_ROWS = new Set(["phases"]);
/** The columns of the core sections that are tables. */
const TABLE_HEADS = new Map([["layer", ["module", "location", "kind"]],
  ["extensions", ["priority", "name", "start", "module"]]]);

// ------------------------------------------------------------------------------------------------ what the page keeps

function stored(key) { try { return window.localStorage.getItem(key); } catch (refused) { return null; } }
function store(key, value) { try { window.localStorage.setItem(key, value); } catch (refused) { /* this tab only */ } }

const page = {
  snapshot: null,                     // the last snapshot received
  boot: null,                         // its console.boot
  selected: stored(PANEL_KEY) || STARTUP,
  paused: stored(PAUSED_KEY) === "true",
  failingSince: 0,                    // when the polls started failing, by this page's clock; 0 while they succeed
  inFlight: false,
  timer: 0,
  since: -1,                          // the newest history point this page holds, by the server's clock; -1 for none
  view: null,                         // what the panel area shows: { key, update(snapshot) }
  tabsKey: "",
  openGroups: new Set(),              // the groups whose boot facts are unfolded, by panel and group
  closedGroups: new Set(),
  secret: null,                       // vidocq.devconsole.secret as typed, on a console open to the network only
};

/**
 * The history the server sends, by panel, group and key -> { kind, unit, points: [{ t, v, max }] }.
 * The page appends to it what each poll brings and never invents a point of its own.
 */
const history = new Map();
/**
 * What the page keeps of each panel with action groups, by panel id, across polls and redraws (spec §4): the open
 * sub-tab (also in localStorage), the action picked per group, and the last result of each action, which a dev
 * reload that removes the action forgets.
 */
const panelStates = new Map();

function panelState(panelId) {
  let state = panelStates.get(panelId);
  if (!state) {
    state = { tab: stored(SUBTAB_KEY + panelId) || MONITORING, chosen: new Map(), results: new Map(),
      choice: stored(CHOICE_KEY + panelId) };
    panelStates.set(panelId, state);
  }
  return state;
}

const $ = (id) => document.getElementById(id);
const tabs = $("tabs");
const panelArea = $("panel");

// ------------------------------------------------------------------------------------------------ DOM, text only

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined && text !== null) e.textContent = String(text);
  return e;
}

function svgEl(tag, attributes, cls) {
  const e = document.createElementNS(SVG, tag);
  for (const [name, value] of Object.entries(attributes || {})) e.setAttribute(name, String(value));
  if (cls) e.setAttribute("class", cls);
  return e;
}

/** A value key as a label: "heap.used" reads "heap used". */
const label = (key) => String(key).replace(/[.-]/g, " ");

// ------------------------------------------------------------------------------------------------ numbers

const MIB = 1024 * 1024;
const GIB = 1024 * MIB;
const numbers = new Intl.NumberFormat("en-US", { maximumFractionDigits: 2 });

const count = (v) => numbers.format(v);

function decimals(v) {
  const abs = Math.abs(v);
  return abs < 10 ? v.toFixed(2) : abs < 100 ? v.toFixed(1) : String(Math.round(v));
}

function bytes(b) {
  const abs = Math.abs(b);
  if (abs < 1024) return numbers.format(Math.round(b)) + " B";
  if (abs < MIB) return numbers.format(Math.round(b / 1024)) + " KB";
  if (abs < 10 * GIB) return numbers.format(Math.round(b / MIB)) + " MB";
  return (b / GIB).toFixed(1) + " GB";
}

function percent(ratio) {
  const p = ratio * 100;
  return (p > 0 && p < 1 ? p.toFixed(2) : p.toFixed(1)) + " %";
}

function duration(nanos) {
  const abs = Math.abs(nanos);
  if (abs < 1e3) return Math.round(nanos) + " ns";
  if (abs < 1e6) return Math.round(nanos / 1e3) + " µs";
  if (abs < 1e9) return decimals(nanos / 1e6) + " ms";
  if (abs < 60e9) return decimals(nanos / 1e9) + " s";
  const s = Math.floor(nanos / 1e9);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), r = s % 60;
  return (h ? h + " h " : "") + (h || m ? m + " min " : "") + r + " s";
}

/**
 * A number in its unit: a value's unit (count, bytes, nanos, ratio), or the unit of a rate: count/s, bytes/s,
 * ratio/s, and share, the rate of a counter of nanoseconds, the share of wall time it measures.
 */
function formatted(v, unit) {
  if (typeof v !== "number" || !Number.isFinite(v)) return "–";
  switch (unit) {
    case "bytes": return bytes(v);
    case "nanos": return duration(v);
    case "ratio": case "share": return percent(v);
    case "count/s": return count(v) + "/s";
    case "bytes/s": return bytes(v) + "/s";
    case "nanos/s": return duration(v) + "/s";
    case "ratio/s": return percent(v) + "/s";
    default: return count(v);
  }
}

/** The unit of the rate of a counter in {@code unit}. */
const rateUnit = (unit) => unit === "nanos" ? "share" : unit + "/s";

// ------------------------------------------------------------------------------------------------ history

const historyKey = (panel, group, key) => panel + "\u0000" + group + "\u0000" + key;

/**
 * Takes in what this poll brought: the points the server had after page.since, appended to what is already drawn,
 * and the new watermark to ask from next time. A panel with no history member leaves its series alone.
 */
function record(snapshot) {
  let newest = page.since;
  for (const panel of snapshot.panels || []) {
    if (!Array.isArray(panel.history)) continue;
    for (const sent of panel.history) {
      const times = sent.t;
      if (!Array.isArray(times) || !Array.isArray(sent.v)) continue;
      const k = historyKey(panel.id, sent.group || "", sent.key);
      let series = history.get(k);
      if (!series) {
        series = { kind: sent.kind, unit: sent.unit, points: [] };
        history.set(k, series);
      }
      series.kind = sent.kind;
      series.unit = sent.unit;
      const ceilings = Array.isArray(sent.max) ? sent.max : null;
      for (let i = 0; i < times.length; i++) {
        const t = times[i];
        if (typeof t !== "number" || t <= page.since) continue;     // never the same point twice
        const v = sent.v[i];
        const max = ceilings && typeof ceilings[i] === "number" ? ceilings[i] : null;
        series.points.push({ t, v: typeof v === "number" ? v : null, max });   // null: a gap, never a zero
        if (t > newest) newest = t;
      }
      if (series.points.length > HISTORY_POINTS) series.points.splice(0, series.points.length - HISTORY_POINTS);
    }
  }
  page.since = newest;
}

/** The value of {@code key} at the tick before this poll, for "+N since last poll", or null. */
function previous(panel, group, key) {
  const series = history.get(historyKey(panel, group, key));
  if (!series || series.points.length < 1) return null;
  return series.points[series.points.length - 1].v;
}

/**
 * The growth per second of a counter between two polls, by the server's clock; a counter that went down started
 * again, and leaves a gap. A counter of nanoseconds grows by the share of wall time it measures.
 */
function rates(points, unit) {
  const out = [];
  for (let i = 1; i < points.length; i++) {
    const a = points[i - 1], b = points[i];
    const dt = b.t - a.t;
    let v = null;
    if (a.v !== null && b.v !== null && dt > 0 && b.v >= a.v) {
      v = (b.v - a.v) * 1000 / dt;
      if (unit === "nanos") v /= 1e9;
    }
    out.push({ t: b.t, v });
  }
  return out;
}

// ------------------------------------------------------------------------------------------------ charts

const FILL_COLORS = ["accent", "accent2", "brass", "good"];
/** A max more than ten times above what a chart shows is not its top: a 30 GB heap max would flatten 50 MB used. */
const CEILING_REACH = 10;

/** The data a chart plots in one scope: per series, its unit and its points, or its ceiling. */
function chartData(chart, panel, group) {
  return chart.series.map((series) => {
    const h = history.get(historyKey(panel, group, series.key));
    const empty = { series, unit: null, points: [], ceiling: null };
    if (!h) return empty;
    if (series.style === "rate") {
      return h.kind === "counter" ? { ...empty, unit: rateUnit(h.unit), points: rates(h.points, h.unit) } : empty;
    }
    if (h.kind !== "gauge") return empty;
    if (series.style === "ceiling") {
      for (let i = h.points.length - 1; i >= 0; i--) {
        if (h.points[i].max !== null) return { ...empty, unit: h.unit, ceiling: h.points[i].max };
      }
      return empty;
    }
    return { ...empty, unit: h.unit, points: h.points };
  });
}

/** A round top for an axis: 1, 2, 2.5, 4, 5 or 8 times a power of ten, of the unit it is read in. */
function niceTop(v, unit) {
  let scale = 1;
  if (unit === "bytes" || unit === "bytes/s") scale = v >= 10 * GIB ? GIB : v >= MIB ? MIB : v >= 1024 ? 1024 : 1;
  const x = v / scale;
  if (!(x > 0)) return unit === "ratio" || unit === "share" ? 0.01 : 1;
  const exp = Math.pow(10, Math.floor(Math.log10(x)));
  for (const m of [1, 2, 2.5, 4, 5, 8, 10]) if (m * exp >= x - 1e-12) return m * exp * scale;
  return 10 * exp * scale;
}

/** The segments of a series to draw: its points in the window, cut where a value is absent or polls were missed. */
function segments(points, start, gap) {
  const out = [];
  let current = [];
  let last = null;
  for (const p of points) {
    if (p.t < start) continue;
    if (p.v === null || (last !== null && p.t - last > gap)) {
      if (current.length) out.push(current);
      current = [];
    }
    if (p.v !== null) current.push(p);
    last = p.t;
  }
  if (current.length) out.push(current);
  return out;
}

function pathOf(points, x, y) {
  return points.map((p, i) => (i ? "L" : "M") + x(p.t).toFixed(1) + "," + y(p.v).toFixed(1)).join("");
}

/** A chart's frame: its title, a note, the SVG, its legend. */
function chartBox(chart) {
  const box = el("div", "chart");
  const head = el("div", "ct");
  const note = el("span");
  head.append(el("b", null, chart.title), note);
  const svg = svgEl("svg", { role: "img", "aria-label": chart.title, preserveAspectRatio: "none" });
  const legend = el("div", "legend");
  box.append(head, svg, legend);
  return { chart, box, svg, note, legend };
}

/** Draws {@code box.chart} for one scope of one panel, from the history, by the server's time {@code now}. */
function drawChart(box, panel, group, now, pollMillis) {
  const { svg, note, legend } = box;
  const data = chartData(box.chart, panel, group);
  const w = Math.max(260, Math.round(svg.getBoundingClientRect().width || 520));
  const h = 150, T = 8, B = 20;
  const start = now - WINDOW_MILLIS;
  const gap = Math.max(3 * pollMillis, 3000);

  // what is stacked on what: the running top of the AREA and STACKED series, by time
  let stack = new Map();
  for (const d of data) {
    if (d.series.style === "area") {
      stack = new Map(d.points.filter((p) => p.v !== null).map((p) => [p.t, p.v]));
      d.base = null;
    } else if (d.series.style === "stacked") {
      const base = stack;
      d.base = base;
      d.points = d.points.map((p) => ({ t: p.t, v: p.v === null || !base.has(p.t) ? null : base.get(p.t) + p.v }));
      stack = new Map(d.points.filter((p) => p.v !== null).map((p) => [p.t, p.v]));
    }
  }

  // one scale per unit: the first on the left axis, the second on the right one
  const units = [...new Set(data.filter((d) => d.unit).map((d) => d.unit))];
  const scales = new Map();
  for (const unit of units) {
    let highest = 0, limit = 0;
    for (const d of data) {
      if (d.unit !== unit) continue;
      if (d.series.style === "ceiling") { limit = Math.max(limit, d.ceiling || 0); continue; }
      for (const p of d.points) {
        if (p.t < start || p.v === null) continue;
        highest = Math.max(highest, p.v);
        if (d.series.style !== "rate" && p.max !== null && p.max !== undefined) limit = Math.max(limit, p.max);
      }
    }
    // up to the max the values can reach, unless it is so far above them that they would draw a flat line
    const top = limit > 0 && limit >= highest && highest * CEILING_REACH >= limit ? limit
      : niceTop(highest * 1.08, unit);
    scales.set(unit, top);
  }
  const L = 62, R = units.length > 1 ? 62 : 12;
  const iw = w - L - R, ih = h - T - B;
  const x = (t) => L + iw * (t - start) / WINDOW_MILLIS;
  const yOf = (unit) => (v) => T + ih - (Math.max(0, Math.min(v, scales.get(unit))) / scales.get(unit)) * ih;

  const nodes = [];
  units.slice(0, 2).forEach((unit, side) => {
    const top = scales.get(unit);
    for (const tick of [0, top / 2, top]) {
      const yy = yOf(unit)(tick);
      if (side === 0) nodes.push(svgEl("line", { x1: L, x2: w - R, y1: yy.toFixed(1), y2: yy.toFixed(1) }, "grid"));
      const text = svgEl("text", side === 0
        ? { x: L - 7, y: (yy + 3.5).toFixed(1), "text-anchor": "end" }
        : { x: w - R + 7, y: (yy + 3.5).toFixed(1), "text-anchor": "start" }, "axis");
      text.textContent = formatted(tick, unit);
      nodes.push(text);
    }
  });
  for (const [xx, text, anchor] of [[L, "−5 min", "start"], [L + iw / 2, "−2:30", "middle"], [w - R, "now", "end"]]) {
    const t = svgEl("text", { x: xx, y: h - 4, "text-anchor": anchor }, "axis");
    t.textContent = text;
    nodes.push(t);
  }

  // the series, with a color each, and the legend
  const hasFill = data.some((d) => d.series.style === "area" || d.series.style === "stacked");
  const lineColors = hasFill ? ["brass", "crit", "accent", "good"] : ["accent", "brass", "crit", "good"];
  let fills = 0, lines = 0, drawn = false, ceilingNote = null;
  const legendItems = [];
  for (const d of data) {
    const style = d.series.style;
    const key = d.series.key;
    if (style === "ceiling") {
      if (d.ceiling !== null && d.unit && d.ceiling <= scales.get(d.unit)) {
        const yy = yOf(d.unit)(d.ceiling).toFixed(1);
        nodes.push(svgEl("line", { x1: L, x2: w - R, y1: yy, y2: yy }, "ceiling"));
      }
      if (d.ceiling !== null && d.unit) ceilingNote = "max " + formatted(d.ceiling, d.unit);
      legendItems.push(["ceiling", "max", d.ceiling !== null ? formatted(d.ceiling, d.unit) : "–"]);
      continue;
    }
    const filled = style === "area" || style === "stacked";
    const color = filled ? FILL_COLORS[fills++ % FILL_COLORS.length] : lineColors[lines++ % lineColors.length];
    let latest = null;
    if (d.unit) {
      const y = yOf(d.unit);
      for (const part of segments(d.points, start, gap)) {
        drawn = true;
        const line = pathOf(part, x, y);
        if (style === "area") {
          const first = part[0], last = part[part.length - 1];
          nodes.push(svgEl("path", { d: line + "L" + x(last.t).toFixed(1) + "," + y(0).toFixed(1) + "L"
            + x(first.t).toFixed(1) + "," + y(0).toFixed(1) + "Z" }, "fill-" + color));
          nodes.push(svgEl("path", { d: line }, "line-" + color));
        } else if (style === "stacked") {
          let back = "";
          for (let i = part.length - 1; i >= 0; i--) {
            const base = d.base.get(part[i].t) || 0;
            back += "L" + x(part[i].t).toFixed(1) + "," + y(base).toFixed(1);
          }
          nodes.push(svgEl("path", { d: line + back + "Z" }, "fill-" + color));
        } else {
          nodes.push(svgEl("path", { d: line }, "line-" + color));
        }
      }
      const points = d.points;
      const end = points.length ? points[points.length - 1] : null;
      if (end && end.v !== null && end.t >= start && style !== "stacked") {
        nodes.push(svgEl("circle", { cx: x(end.t).toFixed(1), cy: y(end.v).toFixed(1), r: 3 }, "end-" + color));
      }
      if (end && end.v !== null) {
        // the legend shows the value itself, not what it is stacked on
        latest = style === "stacked" ? end.v - (d.base.get(end.t) || 0) : end.v;
      }
    }
    legendItems.push([color, label(key), latest === null ? "–" : formatted(latest, d.unit)]);
  }
  if (!drawn) {
    const waiting = svgEl("text", { x: L + iw / 2, y: T + ih / 2, "text-anchor": "middle" }, "waiting");
    waiting.textContent = data.some((d) => d.series.style === "rate") ? "a rate needs two polls…" : "no value yet";
    nodes.push(waiting);
  }

  svg.setAttribute("viewBox", "0 0 " + w + " " + h);
  svg.replaceChildren(...nodes);
  note.textContent = ceilingNote !== null ? ceilingNote
    : data.every((d) => d.series.style === "rate") ? "per second"
      : units.length === 1 && units[0] === "ratio" && scales.get("ratio") === 1 ? "0–100 %" : "";
  legend.replaceChildren(...legendItems.map(([color, text, value]) => {
    const item = el("span");
    item.append(el("i", "sw-" + color), text + " ", el("b", null, value));
    return item;
  }));
}

// ------------------------------------------------------------------------------------------------ building blocks

/** A tile for one value: its label, the value, how much it grew since the last poll, a fill bar for a max. */
function tile(key) {
  const root = el("div", "tile");
  const k = el("div", "k");
  k.append(el("span", null, label(key)));
  const v = el("div", "v", "–");
  const delta = el("div", "delta");
  delta.hidden = true;
  const bar = el("div", "bar");
  const fill = el("i");
  bar.append(fill);
  bar.hidden = true;
  root.append(k, v, delta, bar);
  return { root, v, delta, bar, fill };
}

function setTile(t, value, before) {
  t.v.replaceChildren();
  t.v.className = "v";
  t.bar.hidden = true;
  t.delta.hidden = true;
  switch (value.kind) {
    case "gauge": {
      t.v.append(formatted(value.value, value.unit));
      if (typeof value.max === "number" && value.max > 0) {
        if (!(value.unit === "ratio" && value.max === 1)) {
          t.v.append(el("small", null, " of " + formatted(value.max, value.unit)));
        }
        const ratio = Math.max(0, Math.min(1, value.value / value.max));
        t.bar.hidden = false;
        t.fill.style.width = (ratio * 100).toFixed(1) + "%";
        t.fill.className = ratio >= 0.9 ? "hot" : "";
      }
      break;
    }
    case "counter":
      t.v.append(formatted(value.value, value.unit));
      if (typeof before === "number") {
        const grown = value.value - before;
        t.delta.textContent = grown >= 0 ? "+" + formatted(grown, value.unit) + " since last poll"
          : "started again since last poll";
        t.delta.hidden = false;
      }
      break;
    case "duration":
      t.v.append(duration(value.nanos));
      break;
    case "text":
      t.v.className = "v text";
      t.v.append(value.value === null || value.value === undefined ? "" : String(value.value));
      break;
    default:
      t.v.append(el("span", "absent", value.reason || "not available"));
  }
}

/**
 * A table of a sample, its columns and rows, drawn in {@code holder}; a cell of a REPLAY_COLUMN column that replays an
 * action is drawn as a Replay button, and a cell of an EDIT_COLUMN column that edits its row as an Edit button (and a
 * reset button on a changed row); such a column's header is left blank when at least one cell is a button.
 * {@code keep}, when given, keeps only the rows whose replay cell names an action it accepts, by id, as a group tab
 * does; with no row kept, the table is a line that says so.
 */
function sampleTable(value, panelId, keep, holder) {
  const table = el("table", "ext sample");
  const columns = value.columns || [];
  const rows = value.rows || [];
  const at = { replay: columns.indexOf(REPLAY_COLUMN), edit: columns.indexOf(EDIT_COLUMN) };
  const numeric = numericColumns(value.rows || []);
  const editing = editingRow(panelId, holder, columns, rows);
  const body = el("tbody");
  let kept = 0;
  rows.forEach((row, index) => {
    if (keep && !(at.replay >= 0 && keep(replayTarget(row[at.replay])))) return;
    kept++;
    const line = rowEdit(panelId, holder, at.edit >= 0 ? row[at.edit] : null, columns, index === editing);
    const tr = el("tr");
    row.forEach((cell, i) => tr.append(sampleCell(cell, i, at, line, numeric)));
    body.append(tr);
  });
  if (keep && !kept) return el("p", "absent", "No call yet");
  const blank = new Set([...(body.querySelector("button.replay") ? [at.replay] : []),
    ...(body.querySelector("button.edit") ? [at.edit] : [])]);
  const head = el("tr");
  columns.forEach((column, i) => head.append(el("th", null, blank.has(i) ? "" : column)));
  const thead = el("thead");
  thead.append(head);
  table.append(thead, body);
  const scroll = el("div", "scroll");
  scroll.append(table);
  return scroll;
}

/**
 * One cell of a sample's table: a Replay button, the Edit and reset buttons of an edit, the open field of the row's
 * edit, or the cell's text, cut past LONG_CELL and shown whole on hover. {@code line} is the row's edit (rowEdit).
 */
function sampleCell(cell, i, at, line, numeric) {
  if (i === at.replay) {
    const button = replayButton(line.panelId, cell);
    if (button) return cellOf(button);
  }
  if (line.plan && i === at.edit) return line.offered ? cellOf(...editButtons(line)) : el("td");
  if (line.open && i === line.plan.column) return editingCell(line.plan);
  const td = el("td", numeric[i] ? "n" : null, cell);
  if (cell.length > LONG_CELL) td.title = cell;
  const note = line.plan && i === line.plan.column ? rowNotes.get(noteKey(line)) : null;
  if (note) td.append(el("div", "edit-note " + STATE_CLASS.get(note.state), note.summary));
  return td;
}

const cellOf = (...nodes) => {
  const td = el("td");
  td.append(...nodes);
  return td;
};

// ------------------------------------------------------------------------------------------------ an edit in place

/**
 * The one edit open on the page, or null: { panelId, holder, identity, plan, box, control, message, sending, focus }.
 * Its box, the field with its tick and cross and the line of a refusal, is the same element from poll to poll, so the
 * text typed in it stays; an Edit on another row cancels it.
 */
let openEdit = null;
/** The table drawn last in each holder, { text, draw }: a poll that changed nothing leaves an open edit alone. */
const tableDraws = new WeakMap();
/** The last outcome of a row's edit or reset, by panel and edit, until the next boot: shown under its value. */
const rowNotes = new Map();

/**
 * Draws {@code value}, a sample's table, in {@code holder} on a poll. While an edit is open in it and the table did not
 * change, it is left as it is: a list stays open and a field keeps its caret.
 */
function drawSampleTable(holder, value, panelId, keep) {
  const text = JSON.stringify([value.columns, value.rows]);
  const last = tableDraws.get(holder);
  if (last && last.text === text && openEdit !== null && openEdit.holder === holder) return;
  const draw = () => {
    redrawTable(holder, sampleTable(value, panelId, keep, holder));
    restoreEditFocus();
  };
  tableDraws.set(holder, { text, draw });
  draw();
}

/** Draws again the table last drawn in {@code holder}. */
function redrawHolder(holder) {
  const last = tableDraws.get(holder);
  if (last) last.draw();
}

/**
 * The row of {@code rows} the open edit lives on, if it is in this table, wherever a poll moved it; -1 otherwise. An
 * edit whose row is gone closes.
 */
function editingRow(panelId, holder, columns, rows) {
  const open = openEdit;
  if (open === null || open.panelId !== panelId || open.holder !== holder) return -1;
  const at = keptEdit(open.identity, columns, rows);
  if (at < 0) openEdit = null;
  return at;
}

/**
 * What a row's edit cell offers, { panelId, holder, plan, offered, open }: plan, readEdit's, or null for a cell that
 * is no edit; offered when its action is one of the panel's, sent without a confirmation; open when it is the open
 * edit. A cell that is an edit of no such action is left empty.
 */
function rowEdit(panelId, holder, cell, columns, open) {
  const plan = readEdit(cell, columns);
  const offered = plan !== null && sentAtOnce(panelId, plan.action);
  return { panelId, holder, plan, offered, open: plan !== null && open };
}

/** Whether {@code actionId} is an action of the panel that asks no confirmation: a row's button sends it at once. */
function sentAtOnce(panelId, actionId) {
  const row = actionRows.get(actionKey(panelId, actionId));
  return !!row && !row.confirms;
}

const noteKey = (line) => line.panelId + "\u0000" + editIdentity(line.plan);

/** A small button showing {@code icon}, named {@code name} for a screen reader and on hover. */
function iconButton(icon, name, cls) {
  const button = el("button", "icon " + cls, icon);
  button.type = "button";
  button.title = name;
  button.setAttribute("aria-label", name);
  return button;
}

/** The buttons of an edit cell: Edit, and the reset of a row that changed and whose reset is an action of the panel. */
function editButtons(line) {
  const plan = line.plan;
  const edit = el("button", "edit", "Edit");
  edit.type = "button";
  edit.title = "Edit this value in place";
  edit.classList.toggle("editing-now", line.open);
  edit.addEventListener("click", () => startEdit(line));
  const undo = undoCall(plan);
  if (!undo || !sentAtOnce(line.panelId, undo.action)) return [edit];
  const row = actionRows.get(actionKey(line.panelId, undo.action));
  const reset = iconButton("\u21BA", row.label, "undo");
  reset.addEventListener("click", async () => {
    reset.disabled = true;
    const outcome = await callAction(line.panelId, undo.action, undo.body);
    reset.disabled = false;
    rowNotes.set(noteKey(line), outcome);
    redrawHolder(line.holder);
  });
  return [edit, reset];
}

/** The input of a field valueField described: a list, a number field, or a text field showing its hint. */
function shapedInput(field) {
  const input = field.kind === "choice" ? choiceInput(field.options) : textInput();
  if (field.kind === "number") {
    input.type = "number";
    input.step = field.step;
  } else if (field.kind === "text") {
    input.placeholder = field.placeholder;
  }
  return input;
}

/** Opens the edit of {@code line}'s row, closing the one open elsewhere, and puts the caret in its field. */
function startEdit(line) {
  const plan = line.plan;
  const field = editField(plan);
  const control = shapedInput(field);
  control.value = field.value;
  control.setAttribute("aria-label", "New " + plan.argument);
  const apply = iconButton("\u2713", "Apply", "apply");
  const cancel = iconButton("\u2715", "Cancel", "cancel");
  const fieldBox = el("span", "edit-box");
  fieldBox.append(control, apply, cancel);
  const message = el("div", "edit-error");
  message.hidden = true;
  const box = el("div", "edit-wrap");
  box.append(fieldBox, message);
  const edit = { panelId: line.panelId, holder: line.holder, identity: editIdentity(plan), plan, box, control,
    message, sending: false, focus: null, read: () => control.value };
  control.addEventListener("keydown", (event) => {
    const what = editKey(event.key);
    if (!what) return;
    event.preventDefault();
    if (what === "apply") applyEdit(edit);
    else closeEdit(edit);
  });
  apply.addEventListener("click", () => applyEdit(edit));
  cancel.addEventListener("click", () => closeEdit(edit));
  const before = openEdit;
  openEdit = edit;
  rowNotes.delete(noteKey(line));
  if (before !== null && before.holder !== line.holder) redrawHolder(before.holder);
  redrawHolder(line.holder);
  control.focus();
  if (typeof control.select === "function" && control.tagName === "INPUT") control.select();
}

/** Closes {@code edit} if it is the open one: its cell shows its text again, and nothing is sent. */
function closeEdit(edit) {
  if (openEdit !== edit || edit.sending) return;
  openEdit = null;
  redrawHolder(edit.holder);
}

/**
 * Sends {@code edit}: its action with the cell's arguments and the typed value. A refusal shows under the field, which
 * stays open; any other outcome closes the edit and shows under the value until the reload.
 */
async function applyEdit(edit) {
  if (openEdit !== edit || edit.sending) return;
  edit.sending = true;
  for (const c of edit.box.querySelectorAll("input, select, button")) c.disabled = true;
  const outcome = await callAction(edit.panelId, edit.plan.action, editBody(edit.plan, edit.read()));
  edit.sending = false;
  for (const c of edit.box.querySelectorAll("input, select, button")) c.disabled = false;
  if (outcome.state === "error") {
    edit.message.textContent = outcome.summary;
    edit.message.hidden = false;
    if (openEdit === edit) edit.control.focus();
    return;
  }
  rowNotes.set(edit.panelId + "\u0000" + edit.identity, outcome);
  closeEdit(edit);
}

/** The cell of the open edit: its box, moved from the table drawn before, noting where the caret was. */
function editingCell(plan) {
  const edit = openEdit;
  edit.plan = plan;
  const active = document.activeElement;
  if (active && edit.box.contains(active)) {
    edit.focus = { element: active, start: active.selectionStart, end: active.selectionEnd };
  }
  const td = cellOf(edit.box);
  td.className = "editing";
  return td;
}

/** Puts the caret back where it was in the open edit's field, after a poll moved its box to a new table. */
function restoreEditFocus() {
  const edit = openEdit;
  if (edit === null || edit.focus === null || !edit.box.isConnected) return;
  const { element, start, end } = edit.focus;
  edit.focus = null;
  element.focus({ preventScroll: true });
  if (typeof start === "number" && typeof end === "number") element.setSelectionRange(start, end);
}

/**
 * Puts {@code next}, a table or the line that stands for it, in {@code holder} on every poll. A table goes into the
 * scrolling box already there rather than a new one: its horizontal scroll, and a drag of its scrollbar under way,
 * survive the poll instead of jumping back to the left.
 */
function redrawTable(holder, next) {
  const box = holder.childElementCount === 1 ? holder.firstElementChild : null;
  if (box && box.classList.contains("scroll") && next.classList.contains("scroll")) {
    const left = box.scrollLeft;
    box.replaceChildren(...next.childNodes);
    box.scrollLeft = left;
    return;
  }
  holder.replaceChildren(next);
}

/**
 * A link the server vouched for: an absolute http or https URL, opened in a new tab that cannot reach this page.
 * Anything else stays text: the page never builds a link from a string a panel wrote.
 */
function linkTo(href, text) {
  if (typeof href !== "string" || !/^https?:\/\//.test(href)) return document.createTextNode(text);
  const a = el("a", "link", text);
  a.href = href;
  a.target = "_blank";
  a.rel = "noopener noreferrer";
  return a;
}

/**
 * The links a panel declared, such as the Swagger UI, as buttons under its title: a named line with an href. A route
 * that can be opened stays in its table, where its method and handler say what it is.
 */
function openButtons(lines) {
  const links = (lines || []).map(splitLine).filter((line) => line.href && typeof line.key === "string");
  if (!links.length) return null;
  const bar = el("div", "opens");
  for (const link of links) {
    const button = linkTo(link.href, link.key);
    if (button.nodeType === Node.ELEMENT_NODE) {
      button.className = "open";
      button.title = link.href;
    }
    bar.append(button);
  }
  return bar;
}

// ------------------------------------------------------------------------------------------------ actions

/** The time of an outcome, by the server's clock, as the reader's local time of day. */
const clockTime = (t) => typeof t === "number" ? new Date(t).toLocaleTimeString() : "";

/** Past this many actions, a panel's actions get a text filter. */
const FILTER_FROM = 10;
/** The header of a sample table column whose cells replay an action: PanelSample.REPLAY_COLUMN. */
const REPLAY_COLUMN = "replay";
/** The characters past which a cell of a sample's table is cut (console.css, .ext.sample td) and shown whole on hover. */
const LONG_CELL = 48;
/** What a panel writes in place of a secret: a replay leaves it for the user to type again. */
const MASKED = "***";
/** The rows of the actions on the page, by panel and action: what a Replay button fills. */
const actionRows = new Map();
const actionKey = (panelId, actionId) => panelId + "\u0000" + actionId;
const isObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v);

/**
 * The panel's own action bar, in a dev launch only (the snapshot then lists the actions): the ungrouped
 * actions, one form each, a text filter above them past FILTER_FROM. A confirmation is asked inline, never with the
 * browser's blocking dialog. The request is a same-origin fetch with the token of the page's document.
 */
/**
 * The bar of the actions of no group, {bar, apply}: it shows the rows {@code offered} keeps whose text holds the
 * filter's words, and apply shows them again after the panel's choice changed.
 */
function actionsBar(rows, offered) {
  if (!rows.length) return null;
  const bar = el("div", "actions");
  let words = "";
  const apply = () => {
    for (const row of rows) row.root.hidden = !offered(row) || (words !== "" && !row.text.includes(words));
  };
  if (rows.length > FILTER_FROM) {
    const filter = el("input", "action-filter");
    filter.type = "search";
    filter.placeholder = "Filter " + rows.length + " actions";
    filter.autocomplete = "off";
    filter.spellcheck = false;
    filter.addEventListener("input", () => {
      words = filter.value.trim().toLowerCase();
      apply();
    });
    bar.append(filter);
  }
  bar.append(...rows.map((row) => row.root));
  apply();
  return { bar, apply };
}

/** A list of {@code values}, the first selected. */
function choiceInput(values) {
  const input = el("select");
  for (const value of values) {
    const option = el("option", null, value);
    option.value = value;
    input.append(option);
  }
  return input;
}

/** A text field of 200 characters at most, the console's limit. */
function textInput() {
  const input = el("input");
  input.type = "text";
  input.maxLength = 200;
  input.autocomplete = "off";
  input.spellcheck = false;
  return input;
}

/**
 * A string argument: a list when the server named the values it accepts, a text field otherwise. A replay that
 * carries a "$shape" turns the text field into the field its shape for this argument asks for (valueField in
 * editor-core.js): a list, a number field, or a text field with a hint; a replay without one makes it a plain text
 * field again (replayField).
 */
function stringField(argument) {
  const wrap = el("label", "arg");
  wrap.append(el("span", null, argument.label || argument.name));
  const fixed = Array.isArray(argument.allowed);
  let input = fixed ? choiceInput(argument.allowed) : textInput();
  input.name = argument.name;
  wrap.append(input);
  const reshape = (field) => {
    const next = shapedInput(field);
    next.name = argument.name;
    next.disabled = input.disabled;
    input.replaceWith(next);
    input = next;
  };
  return {
    name: argument.name,
    root: wrap,
    value: () => input.value,
    /** Fills {@code v}, a masked value as an empty field; {@code shapes}, a replay's "$shape", reshapes it first. */
    fill(v, shapes) {
      // every replay sets the field anew: one without a shape gives back the text field an earlier one reshaped
      const field = replayField(fixed, shapes, argument.name, v);
      if (field) reshape(field);
      if (typeof v === "string") input.value = v === MASKED ? "" : v;
    },
    disable(on) { input.disabled = on; },
  };
}

const SKELETON = new Map([["string", ""], ["number", 0], ["integer", 0], ["boolean", false], ["array", []],
  ["object", {}]]);
const SCALAR_TYPES = new Set(["string", "number", "integer", "boolean"]);
/** What a schema of a form's root may not use: the form would not say what it means. */
const NOT_FORM = ["$ref", "anyOf", "oneOf", "allOf", "not"];
/** What a scalar field's schema may not use. */
const NOT_SCALAR = ["$ref", "properties", "items", "anyOf", "oneOf", "allOf", "not", "patternProperties"];
/** What a nested object's schema may not use: it lists its properties, and nothing else says what it holds. */
const NOT_NESTED = ["$ref", "items", "anyOf", "oneOf", "allOf", "not", "patternProperties"];

/** The kind of a form field of property schema {@code p}: its scalar type, "enum" (of strings), or null. */
function scalarKind(p) {
  if (!isObject(p) || NOT_SCALAR.some((k) => k in p)) return null;
  if (Array.isArray(p.enum)) {
    return (p.type === undefined || p.type === "string") && p.enum.length > 0
      && p.enum.every((v) => typeof v === "string") ? "enum" : null;
  }
  return SCALAR_TYPES.has(p.type) ? p.type : null;
}

/**
 * The generated form of a json argument's schema (editor spec §5), the one place its rule is written: its fields, or
 * null for the JSON editor. The root is "type": "object", with no $ref, anyOf, oneOf, allOf or not; each property is
 * a string, a number, an integer or a boolean, or an enum of strings, or an object ("type": "object") whose own
 * properties all are such scalars, with no $ref and no deeper nesting. A field is { name, kind, definition, required,
 * readOnly, fields }: kind a scalar type, "enum" or "object"; fields, a nested object's own. A readOnly property is
 * never required.
 */
function formShape(schema) {
  if (!isObject(schema) || schema.type !== "object" || NOT_FORM.some((k) => k in schema)) return null;
  return formFields(schema, true);
}

/** The fields of object schema {@code schema}, or null when a property cannot be one; nested: one more level. */
function formFields(schema, nested) {
  if (schema.properties === undefined) return [];
  if (!isObject(schema.properties)) return null;
  const required = new Set(Array.isArray(schema.required) ? schema.required.filter((n) => typeof n === "string")
    : []);
  const fields = [];
  for (const [name, p] of Object.entries(schema.properties)) {
    const readOnly = isObject(p) && p.readOnly === true;
    const field = { name, kind: scalarKind(p), definition: p, required: !readOnly && required.has(name), readOnly,
      fields: null };
    if (field.kind === null) {
      if (!nested || !isObject(p) || p.type !== "object" || !isObject(p.properties)
        || NOT_NESTED.some((k) => k in p)) return null;
      field.kind = "object";
      field.fields = formFields(p, false);
      if (field.fields === null) return null;
    }
    fields.push(field);
  }
  return fields;
}

/**
 * The JSON editor's first value: the required properties, each with its default, or an empty value of its type, a
 * nested object with its own required properties. A property named "__proto__" is a schema-declared name like any
 * other: a bare {} would silently drop a write to that key (or repoint the object's own prototype) instead of
 * storing it, so the object is prototype-less.
 */
function skeleton(schema) {
  const object = Object.create(null);
  const properties = isObject(schema) && isObject(schema.properties) ? schema.properties : {};
  const required = isObject(schema) && Array.isArray(schema.required) ? schema.required : [];
  for (const name of required) {
    if (typeof name !== "string") continue;
    const p = Object.hasOwn(properties, name) && isObject(properties[name]) ? properties[name] : {};
    object[name] = p.default !== undefined ? p.default
      : Array.isArray(p.enum) && p.enum.length ? p.enum[0]
      : p.type === "object" ? skeleton(p)
      : SKELETON.has(p.type) ? structuredClone(SKELETON.get(p.type)) : null;
  }
  return object;
}

/** Whether {@code values} holds a member a panel masked, in it or in an object it holds. */
const hasMasked = (values) => Object.values(values).some((v) => v === MASKED || (isObject(v) && hasMasked(v)));

/** {@code values} without the members a panel masked, at every depth of its objects: the user types those again. */
const unmasked = (values) => Object.fromEntries(Object.entries(values).filter(([, v]) => v !== MASKED)
  .map(([k, v]) => [k, isObject(v) ? unmasked(v) : v]));

/** The media type of a string property that is a query: its field is the query editor (query mode spec §4). */
const QUERY_TYPE = "text/x-query";
/** The keyword of a query property that names its panel's language, and the one of its parameters' property. */
const LANGUAGE = "x-language";
const PARAMETERS_OF = "x-parameters-of";
/** The languages the query editors asked for, by panel and id, each fetched once for the boot languagesBoot. */
const languages = new Map();
let languagesBoot = null;

/**
 * The language {@code id} of panel {@code panelId}, for the query editors (query mode spec §4): a promise of { data,
 * note }, fetched once per boot (a dev reload may bring other entities), only when the snapshot says the panel offers
 * it, and shared by every editor waiting for it; data null and note "no vocabulary: <why>" when it cannot be had.
 */
function panelLanguage(panelId, id) {
  const snapshot = page.snapshot;
  const boot = snapshot && snapshot.console ? snapshot.console.boot : null;
  if (boot !== languagesBoot) {
    languages.clear();
    languagesBoot = boot;
  }
  const key = panelId + "\u0000" + id;
  if (!languages.has(key)) {
    const panel = snapshot && Array.isArray(snapshot.panels) ? snapshot.panels.find((p) => p.id === panelId) : null;
    const offered = !!panel && Array.isArray(panel.languages) && panel.languages.includes(id);
    languages.set(key, offered ? fetchLanguage(panelId, id)
      : Promise.resolve({ data: null, note: "no vocabulary: not offered" }));
  }
  return languages.get(key);
}

/** GET api/language/<panel>/<id>, same-origin, no token: { data, note }, never rejected. */
async function fetchLanguage(panelId, id) {
  let response;
  try {
    response = await fetch("api/language/" + encodeURIComponent(panelId) + "/" + encodeURIComponent(id), {
      headers: { Accept: "application/json" },
    });
  } catch (unreachable) {
    return { data: null, note: "no vocabulary: the console did not answer" };
  }
  if (!response.ok) return { data: null, note: "no vocabulary: " + response.status };
  try {
    return { data: await response.json(), note: "" };
  } catch (unreadable) {
    return { data: null, note: "no vocabulary: unreadable" };
  }
}

/** Past this size a chosen file is not read: the console takes a request of 64 KiB at most. */
const MAX_FILE_BYTES = 60 * 1024;

/**
 * A "Choose file" input for a textarea of CSV text (a string property of "contentMediaType": "text/csv"): the file
 * chosen is read in this browser and replaces the textarea's value; nothing is sent until the form is. It is read as
 * UTF-8, then again as Windows-1252 when that shows a replacement character (a spreadsheet of a decimal-comma locale
 * saves CSV so), the line under the input saying so. A file larger than 60 KiB is not read. The input is cleared after
 * each choice, so the same file can be chosen again; a read overtaken by a newer one, or ending while the form is
 * sent, is dropped. text() is what the form sends: the file's own text, its line ends kept, while the textarea still
 * shows it (a textarea turns \r\n into \n), else the textarea's value.
 */
function fileChooser(target) {
  const root = el("span", "file-choice");
  const file = el("input");
  file.type = "file";
  file.accept = ".csv,text/csv";
  const note = el("span", "file-note");
  let reads = 0;
  let raw = null;                        // the text of the file last read, as read
  file.addEventListener("change", () => {
    note.textContent = "";
    const chosen = file.files && file.files[0];
    file.value = "";
    if (!chosen) return;
    if (chosen.size > MAX_FILE_BYTES) {
      note.textContent = "the file is larger than 60 KiB";
      return;
    }
    const token = ++reads;
    const read = (encoding) => {
      const reader = new FileReader();
      reader.addEventListener("load", () => {
        if (token !== reads) return;
        if (file.disabled) {
          note.textContent = "the form was sent before the file was read: choose it again";
          return;
        }
        const text = typeof reader.result === "string" ? reader.result : "";
        if (encoding === "UTF-8" && text.includes("\uFFFD")) {
          read("windows-1252");
          return;
        }
        raw = text;
        target.value = raw;
        if (encoding !== "UTF-8") note.textContent = "read as Windows-1252 (not UTF-8)";
      });
      reader.addEventListener("error", () => {
        if (token === reads) note.textContent = "the file could not be read";
      });
      reader.readAsText(chosen, encoding);
    };
    read("UTF-8");
  });
  root.append(file, note);
  return {
    root,
    file,
    text: () => raw !== null && target.value === raw.replace(/\r\n?/g, "\n") ? raw : target.value,
  };
}

/**
 * A json argument: a form generated from its schema when formShape accepts it, using required, readOnly, default,
 * description, enum, a string's "format" (a placeholder of its shape; "textarea", a field of several lines, with
 * Choose file when its "contentMediaType" is "text/csv"), a nested object as a fieldset; the code editor of editor.js
 * otherwise, checking and completing against the schema, starting from the required properties. A "JSON" switch shows
 * the form's value in that editor; switching back keeps the values. value() returns the JSON text sent, or throws
 * what is wrong: the editor's own text once it parses as an object, so that an id past 2^53 reaches the server as
 * typed. A query property of the form is the query editor, the vocabulary of panel {@code panelId}'s language it
 * names given to it once fetched; a property holding its parameters, a JSON editor whose schema follows the query.
 */
function jsonField(argument, panelId) {
  const root = el("div", "json-arg");
  const schema = argument.schema;
  const name = argument.label || argument.name;
  const shape = formShape(schema);
  const head = el("div", "json-head");
  head.append(el("span", "json-label", name));
  const note = el("span", "json-note");
  const editor = createEditor({ language: jsonLanguage, data: schema, value: JSON.stringify(skeleton(schema), null, 2),
    rows: 8, label: name });
  editor.textarea.name = argument.name;
  const form = el("div", "json-form");
  const inputs = new Map();             // by field of the shape: { input, kind, text, code }
  const choosers = [];                  // the file inputs of the CSV fields, disabled with the form
  const queries = new Map();            // the query editors by path: { editor, data, followers }
  const followers = [];                 // the parameters editors: { of, follow(text, data) }, joined once all are built
  const raw = el("input");
  raw.type = "checkbox";

  /**
   * The query editor of a query property (spec §4), five lines high: the query language, whose data is the panel's
   * language its x-language names, given to it once fetched; its followers are told its text after each draw.
   */
  function queryEditor(definition, path) {
    const query = { editor: null, data: null, followers: [] };
    query.editor = createEditor({ language: queryLanguage(), data: null, value: "", rows: 5, label: path, needsData: true,
      onDraw: (text) => { for (const follow of query.followers) follow(text, query.data); } });
    const id = definition[LANGUAGE];
    if (typeof id === "string" && id !== "") {
      panelLanguage(panelId, id).then(({ data, note }) => {
        query.data = data;
        query.editor.setData(data, note);
      });
    }
    queries.set(path, query);
    return query.editor;
  }

  /**
   * The JSON editor of a property holding the parameters of the query property its x-parameters-of names, beside it:
   * its schema is that query's parameters(), computed again after each draw of the query; "{}" when it is empty.
   */
  function parametersEditor(definition, path, property) {
    const editor = createEditor({ language: jsonLanguage, data: null, value: "{}", rows: 4, label: path });
    followers.push({ of: path.slice(0, path.length - property.length) + definition[PARAMETERS_OF],
      follow: (text, data) => editor.setData(queryLanguage().parameters(text, data)) });
    return editor;
  }

  /** The label and input of field {@code f}, {@code path} its name from the root, "entity.title". */
  function field(f, path) {
    const definition = f.definition;
    const kind = f.kind;
    const multiLine = kind === "string" && definition.format === "textarea";
    const query = multiLine && definition.contentMediaType === QUERY_TYPE;
    const parameters = multiLine && !query && typeof definition[PARAMETERS_OF] === "string";
    // an editor's buttons and completion list are no part of a label
    const wrap = el(query || parameters ? "div" : "label", "arg");
    wrap.append(el("span", null, f.name + (f.required ? " *" : "") + (f.readOnly ? " (generated)" : "")));
    let input;
    let chooser = null;
    let code = null;
    if (kind === "enum" || kind === "boolean") {
      input = el("select");
      for (const v of ["", ...(kind === "enum" ? definition.enum : ["true", "false"])]) {
        const option = el("option", null, v === "" ? "–" : v);
        option.value = v;
        input.append(option);
      }
    } else if (query || parameters) {
      // A query, or its parameters: a code editor, read, filled and sent as a textarea is, through its own textarea.
      code = query ? queryEditor(definition, path) : parametersEditor(definition, path, f.name);
      input = code.textarea;
      wrap.classList.add("wide");
    } else if (kind === "string" && definition.format === "textarea") {
      // A text of several lines, such as a CSV file: a textarea, read, filled and sent as an input is.
      input = el("textarea", "json-text");
      input.rows = 4;
      input.spellcheck = false;
      wrap.classList.add("wide");
      if (definition.contentMediaType === "text/csv") chooser = fileChooser(input);
    } else {
      input = el("input");
      input.type = "text";
      input.autocomplete = "off";
      input.spellcheck = false;
      if (kind !== "string") input.inputMode = "decimal";
      input.placeholder = f.readOnly ? "generated" : FORMAT_EXAMPLES.get(definition.format) || "";
    }
    if (definition.default !== undefined && definition.default !== null) {
      if (code) code.setValue(String(definition.default));
      else input.value = String(definition.default);
    }
    if (typeof definition.description === "string") {
      // an editor's own tooltips show its diagnostics: its description is the placeholder of an empty text
      if (code) input.placeholder = definition.description;
      else input.title = definition.description;
    }
    input.name = argument.name + "." + path;
    wrap.append(code ? code.root : input);
    if (chooser) {
      wrap.append(chooser.root);
      choosers.push(chooser.file);
    }
    inputs.set(f, { input, kind, text: chooser ? chooser.text : null, code });
    return wrap;
  }

  if (shape) {
    for (const f of shape) {
      if (f.kind !== "object") {
        form.append(field(f, f.name));
        continue;
      }
      // A nested object: a fieldset of its own fields, its name the legend.
      const group = el("fieldset", "json-group");
      group.append(el("legend", null, f.name + (f.required ? " *" : "") + (f.readOnly ? " (generated)" : "")));
      for (const inner of f.fields) group.append(field(inner, f.name + "." + inner.name));
      form.append(group);
    }
    const toggle = el("label", "json-switch");
    toggle.append(raw, el("span", null, "JSON"));
    head.append(toggle);
  }
  // each parameters editor follows the query it names, from now on and from its text of now
  for (const { of, follow } of followers) {
    const query = queries.get(of);
    if (!query) continue;
    query.followers.push(follow);
    follow(query.editor.value(), query.data);
  }
  head.append(note);
  root.append(head);
  if (shape) root.append(form);
  root.append(editor.root);
  const rawMode = () => !shape || raw.checked;
  const show = () => { form.hidden = rawMode(); editor.root.hidden = !rawMode(); };
  show();

  /**
   * The values of {@code fields} as an object, {@code prefix} the path of that object for a refusal; strict, a number
   * that is none is refused. A nested object neither required nor filled in is left out; one that is, its missing
   * required fields refused by their path. A property literally named "__proto__" is a name like any other: a bare
   * {} would silently drop the write, which would then make it forever "required" instead of present.
   */
  function valuesOf(fields, prefix, strict) {
    const object = Object.create(null);
    for (const f of fields) {
      const property = f.name;
      if (f.kind === "object") {
        const inner = valuesOf(f.fields, prefix + property + ".", strict);
        if (!f.required && Object.keys(inner).length === 0) continue;
        if (strict) requireAll(f.fields, inner, prefix + property + ".");
        object[property] = inner;
        continue;
      }
      const { input, kind, text: fileText } = inputs.get(f);
      const text = input.value.trim();
      if (text === "") continue;
      if (kind === "integer" || kind === "number") {
        const n = Number(text);
        const valid = kind === "integer" ? /^-?\d+$/.test(text) : Number.isFinite(n);
        if (!valid && strict) {
          throw new Error(prefix + property + ": not " + (kind === "integer" ? "an integer" : "a number"));
        }
        object[property] = valid ? n : text;
      } else if (kind === "boolean") {
        object[property] = text === "true";
      } else {
        object[property] = fileText ? fileText() : input.value;
      }
    }
    return object;
  }
  /** Refuses the first required field of {@code fields} that {@code object} lacks: "entity.title is required". */
  function requireAll(fields, object, prefix) {
    for (const f of fields) {
      if (f.required && !Object.hasOwn(object, f.name)) throw new Error(prefix + f.name + " is required");
    }
  }
  function formObject(strict) {
    const object = valuesOf(shape, "", strict);
    if (strict) requireAll(shape, object, "");
    return object;
  }
  function editorObject() {
    let value;
    try { value = JSON.parse(editor.value()); } catch (unparsable) { throw new Error(name + ": not valid JSON"); }
    if (!isObject(value)) throw new Error(name + ": not a JSON object");
    return value;
  }
  function toForm(object, fields) {
    for (const f of fields) {
      const property = f.name;
      // Object.hasOwn: a property object lacks, such as "constructor" or "toString", must read as absent, never
      // as the inherited member of that name.
      const v = isObject(object) && Object.hasOwn(object, property) ? object[property] : undefined;
      if (f.kind === "object") {
        toForm(v, f.fields);
        continue;
      }
      const shown = v === undefined || v === null ? "" : typeof v === "object" ? JSON.stringify(v) : String(v);
      const { input, code } = inputs.get(f);
      // an empty parameters editor holds {}, which the schema of a query without parameters accepts
      if (code) code.setValue(shown === "" && typeof f.definition[PARAMETERS_OF] === "string" ? "{}" : shown);
      else input.value = shown;
    }
  }
  raw.addEventListener("change", () => {
    note.textContent = "";
    if (raw.checked) {
      editor.setValue(JSON.stringify(formObject(false), null, 2));
    } else {
      try { toForm(editorObject(), shape); } catch (invalid) { raw.checked = true; note.textContent = invalid.message; }
    }
    show();
  });
  return {
    name: argument.name,
    root,
    value() {
      if (!rawMode()) return JSON.stringify(formObject(true));
      editorObject();                   // refuses a text that is no JSON object, as before
      return editor.value();
    },
    fill(values) {
      if (!isObject(values)) return;
      const kept = unmasked(values);
      editor.setValue(JSON.stringify(kept, null, 2));
      if (shape) toForm(kept, shape);
      note.textContent = hasMasked(values) ? "masked values: type them again" : "";
    },
    disable(on) {
      editor.disable(on);
      for (const c of [raw, ...[...inputs.values()].map((i) => i.input), ...choosers]) c.disabled = on;
      for (const { code } of inputs.values()) if (code) code.disable(on);
    },
  };
}

// ------------------------------------------------------------------------------------------------ JSON viewer

/** Past this many values, a JSON document opens its first level only. */
const JSON_BIG = 500;
/** The key, in a viewer's node state, of what Expand all or Collapse all last set for every node. */
const ALL_NODES = "\u0001all";

/**
 * An integer of a JSON document past what a double holds exactly, such as 9007199254740993: the viewer shows and
 * copies the text the server sent, never the nearest double.
 */
class JsonNumber {
  constructor(source) { this.source = source; }
}

/** Whether {@code v} is an object or an array of a parsed document, which the viewer folds. */
const isContainer = (v) => v !== null && typeof v === "object" && !(v instanceof JsonNumber);

/**
 * {@code text} parsed, an integer past 2^53 kept as its text where the browser gives the source of a value;
 * undefined when it is not JSON. A key "__proto__" is an own property, as JSON.parse always makes it.
 */
function parseJson(text) {
  try {
    return JSON.parse(text, (key, value, context) => typeof value === "number" && !Number.isSafeInteger(value)
      && context && typeof context.source === "string" && /^-?\d+$/.test(context.source)
      ? new JsonNumber(context.source) : value);
  } catch (notJson) {
    return undefined;
  }
}

/** {@code doc} as indented JSON text, a kept integer written as the server sent it where the browser can. */
function jsonText(doc) {
  return JSON.stringify(doc, (key, value) => !(value instanceof JsonNumber) ? value
    : typeof JSON.rawJSON === "function" ? JSON.rawJSON(value.source) : Number(value.source), 2);
}

/** How many values {@code doc} holds, counting stopped past {@code limit}. */
function countValues(doc, limit) {
  let n = 0;
  const stack = [doc];
  while (stack.length && n <= limit) {
    const v = stack.pop();
    n++;
    if (isContainer(v)) for (const child of Object.values(v)) stack.push(child);
  }
  return n;
}

/**
 * A JSON document as a tree (spec §3): keys, strings, numbers and literals coloured, every object and array folding
 * under a ▾/▸ toggle or a click on its summary, Alt+click flipping everything under it too. The first two levels
 * start open, only the first past JSON_BIG values. {@code nodes} holds the fold state by node path, so that a redraw
 * of the same result keeps it; a new result brings a new map. Built with DOM calls and textContent only. null when
 * {@code text} is not JSON.
 */
function jsonViewer(text, nodes) {
  const doc = parseJson(text);
  if (doc === undefined) return null;
  const openDepth = countValues(doc, JSON_BIG) > JSON_BIG ? 1 : 2;
  const root = el("div", "jv");
  const isOpen = (path, depth) => nodes.has(path) ? nodes.get(path)
    : nodes.has(ALL_NODES) ? nodes.get(ALL_NODES) : depth < openDepth;

  /** Sets every object and array under {@code value}, itself included, to {@code open}. */
  function setDeep(value, path, open) {
    const stack = [[value, path]];
    while (stack.length) {
      const [v, p] = stack.pop();
      if (!isContainer(v)) continue;
      nodes.set(p, open);
      for (const [k, child] of Object.entries(v)) stack.push([child, p + "\u0000" + k]);
    }
  }

  function leaf(value) {
    if (value instanceof JsonNumber) return el("span", "jv-number", value.source);
    if (Array.isArray(value)) return el("span", "jv-punct", "[]");
    if (isContainer(value)) return el("span", "jv-punct", "{}");
    if (value === null) return el("span", "jv-literal", "null");
    if (typeof value === "string") return el("span", "jv-string", JSON.stringify(value));
    if (typeof value === "number") return el("span", "jv-number", String(value));
    return el("span", "jv-literal", String(value));
  }

  /** One value: {@code key} its name in its object, null in an array or at the root; {@code tail} its comma. */
  function node(value, key, path, depth, tail) {
    const head = key === null ? [] : [el("span", "jv-key", JSON.stringify(key)), el("span", "jv-punct", ": ")];
    const entries = isContainer(value) ? Object.entries(value) : [];
    if (!entries.length) {
      const line = el("div", "jv-line");
      line.append(el("span", "jv-gap"), ...head, leaf(value));
      if (tail) line.append(el("span", "jv-punct", tail));
      return line;
    }
    const array = Array.isArray(value);
    const box = el("div", "jv-node");
    const line = el("div", "jv-line");
    const toggle = el("button", "jv-toggle");
    toggle.type = "button";
    const opening = el("span", "jv-punct", array ? "[" : "{");
    const summary = el("span", "jv-summary", array ? "[…] " + plural(entries.length, "item", "items")
      : "{…} " + plural(entries.length, "key", "keys"));
    const summaryTail = el("span", "jv-punct", tail);
    line.append(toggle, ...head, opening, summary, summaryTail);
    const children = el("div", "jv-children");
    const closing = el("div", "jv-line");
    closing.append(el("span", "jv-gap"), el("span", "jv-punct", (array ? "]" : "}") + tail));
    box.append(line, children, closing);
    let built = false;
    const show = (open) => {
      if (open && !built) {
        built = true;       // children are drawn the first time they are shown: a folded big document costs little
        entries.forEach(([k, child], i) => children.append(node(child, array ? null : k, path + "\u0000" + k,
          depth + 1, i < entries.length - 1 ? "," : "")));
      }
      toggle.textContent = open ? "▾" : "▸";
      toggle.setAttribute("aria-expanded", String(open));
      toggle.setAttribute("aria-label", open ? "Collapse" : "Expand");
      opening.hidden = !open;
      children.hidden = !open;
      closing.hidden = !open;
      summary.hidden = open;
      summaryTail.hidden = open;
    };
    const flip = (event) => {
      const open = !isOpen(path, depth);
      if (event.altKey) {
        setDeep(value, path, open);
        box.replaceWith(node(value, key, path, depth, tail));
        return;
      }
      nodes.set(path, open);
      show(open);
    };
    toggle.addEventListener("click", flip);
    summary.addEventListener("click", flip);
    show(isOpen(path, depth));
    return box;
  }

  const draw = () => root.replaceChildren(node(doc, null, "", 0, ""));
  draw();
  return {
    root,
    expandAll() { nodes.clear(); nodes.set(ALL_NODES, true); draw(); },
    collapseAll() { nodes.clear(); nodes.set(ALL_NODES, false); draw(); },
    text: () => jsonText(doc),
  };
}

/** Expand all, Collapse all and Copy, for {@code viewer}; a refused clipboard is said on the button, nothing more. */
function viewerTools(viewer) {
  const tools = el("span", "jv-tools");
  const button = (text, run) => {
    const b = el("button", null, text);
    b.type = "button";
    b.addEventListener("click", run);
    tools.append(b);
    return b;
  };
  button("Expand all", () => viewer.expandAll());
  button("Collapse all", () => viewer.collapseAll());
  const copy = button("Copy", async () => {
    let said;
    try {
      await navigator.clipboard.writeText(viewer.text());
      said = "Copied";
    } catch (refused) {
      said = "Clipboard refused";
    }
    copy.textContent = said;
    setTimeout(() => { copy.textContent = "Copy"; }, 2000);
  });
  return tools;
}

/** Whether a content type is JSON. */
const isJsonType = (type) => typeof type === "string" && type.startsWith("application/json");

/**
 * A Download button that saves {@code text} as the file {@code download} (downloadOf's) describes: a Blob of its type,
 * named by downloadName, handed to the browser through a link it clicks. No request is sent.
 */
function downloadTools(text, actionId, download) {
  const tools = el("span", "jv-tools");
  const button = el("button", null, "Download");
  button.type = "button";
  button.addEventListener("click", () => {
    const url = URL.createObjectURL(new Blob([text], { type: download.blob }));
    const link = el("a");
    link.href = url;
    link.download = downloadName(actionId, new Date(), download);
    link.hidden = true;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  });
  tools.append(button);
  return tools;
}

/** Whether a content type is a table of rows: PanelAction.ActionResult.TABLE. */
const isRowsType = (type) => typeof type === "string" && type.startsWith("application/x-rows+json");

/**
 * The body of an answer: CSV as text with Download, rows as a table, JSON through the viewer, anything else as text.
 * {@code panelId} is the panel whose actions a replay cell of rows fills.
 */
function answerBody(answer, nodes, actionId, panelId) {
  const download = downloadOf(answer.contentType);
  if (download) {
    return { view: el("pre", "result-body", answer.body), tools: downloadTools(answer.body, actionId, download) };
  }
  if (isRowsType(answer.contentType)) {
    const rows = readRows(answer.body);
    // a body of another shape is shown as any other JSON (SQL spec §2.2)
    return rows ? rowsBody(rows, answer.body, nodes, panelId) : textOrJson(answer.body, true, nodes);
  }
  if (isGraphType(answer.contentType)) {
    const graph = readGraph(answer.body);
    return graph ? graphBody(graph, answer.body, nodes) : textOrJson(answer.body, true, nodes);
  }
  return textOrJson(answer.body, isJsonType(answer.contentType), nodes);
}

/** Past this many characters a cell is cut with "…", its whole value in its title (SQL spec §2.2). */
const MAX_CELL = 200;
/** The view of each answer of rows, "drawn" (the table) or "json", by the fold state of its body: a redraw keeps it. */
const rowsViews = new WeakMap();

/** The rows each answer of rows has ticked, by the fold state of its body: a redraw keeps them, a new answer starts with none. */
const rowsPicks = new WeakMap();

/**
 * A body of rows (SQL spec §2.2): the table, or the JSON viewer of the same body, with Table / JSON to switch and
 * Copy as CSV, which copies the rows as RFC 4180 CSV; a refused clipboard is said on the button, nothing more. A body
 * whose menu names an action of the panel gets a box to tick on each row and that menu (rowsPicker).
 */
function rowsBody(rows, text, nodes, panelId) {
  const copy = el("button", null, "Copy as CSV");
  copy.type = "button";
  copy.addEventListener("click", async () => {
    let said;
    try {
      await navigator.clipboard.writeText(rowsCsv(rows));
      said = "Copied";
    } catch (refused) {
      said = "Clipboard refused";
    }
    copy.textContent = said;
    setTimeout(() => { copy.textContent = "Copy as CSV"; }, 2000);
  });
  const entries = rows.menu.filter((entry) => actionRows.has(actionKey(panelId, entry.action)));
  if (entries.length && !rowsPicks.has(nodes)) rowsPicks.set(nodes, new Set());
  const picker = entries.length ? rowsPicker(text, panelId, entries, rowsPicks.get(nodes)) : null;
  return switchedBody("rows", "Table", text, nodes, rowsViews, () => rowsTable(rows, panelId, picker),
    picker ? [copy, picker.button] : [copy]);
}

/**
 * A body shown two ways, {@code drawn} (its own view, under the button {@code drawnLabel}) or the JSON viewer of its
 * {@code text}, with the switch between them; {@code views} keeps the way chosen per answer across redraws.
 * {@code tools} go after the switch.
 */
function switchedBody(what, drawnLabel, text, nodes, views, draw, tools) {
  const view = el("div", what + "-view");
  const bar = el("span", "jv-tools");
  const switcher = el("span", "rows-switch");
  switcher.setAttribute("role", "group");
  switcher.setAttribute("aria-label", "Show the " + what + " as");
  const asDrawn = el("button", null, drawnLabel);
  const asJson = el("button", null, "JSON");
  for (const b of [asDrawn, asJson]) b.type = "button";
  const viewerSlot = el("span", "jv-tools");      // the JSON viewer's own tools, while it shows
  switcher.append(asDrawn, asJson);
  bar.append(switcher, ...tools, viewerSlot);
  const show = (mode) => {
    views.set(nodes, mode);
    asDrawn.setAttribute("aria-pressed", String(mode !== "json"));
    asJson.setAttribute("aria-pressed", String(mode === "json"));
    const viewer = mode === "json" ? jsonViewer(text, nodes) : null;
    view.replaceChildren(viewer ? viewer.root : draw());
    viewerSlot.replaceChildren(...(viewer ? [viewerTools(viewer)] : []));
  };
  asDrawn.addEventListener("click", () => show("drawn"));
  asJson.addEventListener("click", () => show("json"));
  show(views.get(nodes) === "json" ? "json" : "drawn");
  return { view, tools: bar };
}

/**
 * The menu of a body of rows on its ticked rows {@code picked}: a "Selected rows" button, which opens it from the
 * keyboard, and open(x, y), which a right-click calls. An entry fills the form of its action with the ticked rows'
 * values (menuArguments) and sends nothing, as a replay does. Escape, a click elsewhere or a scroll closes it.
 */
function rowsPicker(text, panelId, entries, picked) {
  const button = el("button", "rows-picked");
  button.type = "button";
  button.setAttribute("aria-haspopup", "menu");
  let menu = null;
  const changed = () => {
    button.textContent = picked.size ? picked.size + " selected ▾" : "Selected rows ▾";
    button.disabled = picked.size === 0;
  };
  function close() {
    if (!menu) return;
    menu.remove();
    menu = null;
    document.removeEventListener("pointerdown", outside, true);
    document.removeEventListener("keydown", keys, true);
    window.removeEventListener("scroll", close, true);
  }
  function outside(event) {
    if (menu && !menu.contains(event.target)) close();
  }
  function keys(event) {
    if (!menu) return;
    const items = [...menu.querySelectorAll("button")];
    const at = items.indexOf(document.activeElement);
    if (event.key === "Escape") {
      close();
      button.focus();
    } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      items[(at + (event.key === "ArrowDown" ? 1 : items.length - 1)) % items.length].focus();
    } else {
      return;
    }
    event.preventDefault();
  }
  function open(x, y) {
    close();
    if (!picked.size) return;
    menu = el("ul", "row-menu");
    menu.setAttribute("role", "menu");
    menu.setAttribute("aria-label", picked.size + (picked.size === 1 ? " row" : " rows"));
    const head = el("li", "row-menu-head", picked.size + (picked.size === 1 ? " row selected" : " rows selected"));
    head.setAttribute("role", "presentation");
    menu.append(head);
    for (const entry of entries) {
      const item = el("li");
      item.setAttribute("role", "presentation");
      const choice = el("button", null, entry.label);
      choice.type = "button";
      choice.setAttribute("role", "menuitem");
      choice.addEventListener("click", () => {
        close();
        const row = actionRows.get(actionKey(panelId, entry.action));
        const values = menuArguments(entry, text, [...picked]);
        if (row && values) row.fill(values);
      });
      item.append(choice);
      menu.append(item);
    }
    document.body.append(menu);
    const room = menu.getBoundingClientRect();
    menu.style.left = Math.max(4, Math.min(x, window.innerWidth - room.width - 4)) + "px";
    menu.style.top = Math.max(4, Math.min(y, window.innerHeight - room.height - 4)) + "px";
    document.addEventListener("pointerdown", outside, true);
    document.addEventListener("keydown", keys, true);
    window.addEventListener("scroll", close, true);
    menu.querySelector("button").focus();
  }
  button.addEventListener("click", () => {
    const at = button.getBoundingClientRect();
    open(at.left, at.bottom + 2);
  });
  changed();
  return { button, picked, open, changed };
}

/**
 * The table of {@code rows}: a header per column, its type dimmed under its name, kept in view while the rows scroll;
 * NULL dimmed, an empty string an empty cell; a value past MAX_CELL characters cut with "…", the whole of it in the
 * cell's title; "more rows not shown" under them when there are more. A cell of a REPLAY_COLUMN column that replays an
 * action of the panel is a button named after that action; its header is left blank. With a {@code picker}, each row
 * starts with a box to tick, Shift ticking the rows since the last one ticked, the header's box all of them or none,
 * and a right-click on a row opens the picker's menu, on that row alone when it was not ticked.
 */
function rowsTable(rows, panelId, picker) {
  const box = el("div", "rows-box");
  const scroll = el("div", "rows-scroll");
  const table = el("table", "rows");
  const body = el("tbody");
  const buttons = new Set();               // the columns where a cell is a replay button
  const ticks = [];                        // each row's box, when the rows can be ticked
  const lines = [];
  let all = null;
  let last = null;
  const sync = () => {
    ticks.forEach((tick, r) => {
      tick.checked = picker.picked.has(r);
      lines[r].classList.toggle("picked", tick.checked);
    });
    all.checked = picker.picked.size > 0 && picker.picked.size === rows.rows.length;
    all.indeterminate = picker.picked.size > 0 && !all.checked;
    picker.changed();
  };
  rows.rows.forEach((row, r) => {
    const tr = el("tr");
    lines.push(tr);
    if (picker) {
      const td = el("td", "pick");
      const tick = el("input");
      tick.type = "checkbox";
      tick.setAttribute("aria-label", "Select row " + (r + 1));
      tick.addEventListener("click", (event) => {
        const from = event.shiftKey && last !== null ? Math.min(last, r) : r;
        const to = event.shiftKey && last !== null ? Math.max(last, r) : r;
        for (let i = from; i <= to; i++) {
          if (tick.checked) picker.picked.add(i); else picker.picked.delete(i);
        }
        last = r;
        sync();
      });
      ticks.push(tick);
      td.append(tick);
      tr.append(td);
      tr.addEventListener("contextmenu", (event) => {
        event.preventDefault();
        if (!picker.picked.has(r)) {
          picker.picked.clear();
          picker.picked.add(r);
          last = r;
          sync();
        }
        picker.open(event.clientX, event.clientY);
      });
    }
    row.forEach((cell, i) => {
      const td = el("td");
      const button = rows.columns[i].name === REPLAY_COLUMN ? replayButton(panelId, cell) : null;
      if (button) {
        buttons.add(i);
        button.textContent = actionRows.get(actionKey(panelId, replayTarget(cell))).label;
        td.append(button);
      } else if (cell === null) {
        td.className = "rows-null";
        td.textContent = "NULL";
      } else {
        const whole = String(cell);
        if (whole.length > MAX_CELL) {
          const high = /[\uD800-\uDBFF]/.test(whole[MAX_CELL - 1]);      // never half a character
          td.textContent = whole.slice(0, high ? MAX_CELL - 1 : MAX_CELL) + "…";
          td.title = whole;
        } else {
          td.textContent = whole;
        }
        if (typeof cell === "number") td.className = "n";
      }
      tr.append(td);
    });
    body.append(tr);
  });
  const head = el("tr");
  if (picker) {
    const th = el("th", "pick");
    all = el("input");
    all.type = "checkbox";
    all.setAttribute("aria-label", "Select every row");
    all.addEventListener("change", () => {
      picker.picked.clear();
      if (all.checked) rows.rows.forEach((row, r) => picker.picked.add(r));
      sync();
    });
    th.append(all);
    head.append(th);
  }
  rows.columns.forEach((column, i) => {
    const th = el("th");
    if (!buttons.has(i)) {
      th.append(el("span", "rows-name", column.name));
      if (column.type) th.append(el("span", "rows-type", column.type));
    }
    head.append(th);
  });
  const thead = el("thead");
  thead.append(head);
  table.append(thead, body);
  scroll.append(table);
  box.append(scroll);
  if (rows.more) box.append(el("p", "rows-more", "more rows not shown"));
  if (picker) sync();
  return box;
}

/**
 * {@code text} through the JSON viewer, with its tools, when {@code json} and it parses; as text otherwise, a body
 * that claims JSON but is none included. {@code nodes} is the viewer's fold state.
 */
function textOrJson(text, json, nodes) {
  const viewer = json ? jsonViewer(text, nodes) : null;
  if (!viewer) return { view: el("pre", "result-body", text), tools: null };
  return { view: viewer.root, tools: viewerTools(viewer) };
}

// ------------------------------------------------------------------------------------------------ a graph

/** Whether a content type is a graph: PanelAction.ActionResult.GRAPH. */
const isGraphType = (type) => typeof type === "string" && type.startsWith("application/x-graph+json");
/** The view of each answer of a graph, "drawn" or "json", and its chosen box, by the fold state of its body. */
const graphViews = new WeakMap();
const graphChosen = new WeakMap();
/** The length and half width of an arrowhead. */
const ARROW_LENGTH = 9;
const ARROW_HALF = 4.5;

/** The points of an arrowhead whose tip is at (x, y), coming from (fromX, fromY). */
function arrowHead(fromX, fromY, x, y) {
  const length = Math.hypot(x - fromX, y - fromY) || 1;
  const ux = (x - fromX) / length;
  const uy = (y - fromY) / length;
  const bx = x - ARROW_LENGTH * ux;
  const by = y - ARROW_LENGTH * uy;
  const at = (px, py) => Math.round(px * 10) / 10 + "," + Math.round(py * 10) / 10;
  return [at(x, y), at(bx - ARROW_HALF * uy, by + ARROW_HALF * ux), at(bx + ARROW_HALF * uy, by - ARROW_HALF * ux)]
    .join(" ");
}

/** A graph body: its drawing, or the JSON viewer of the same body, with Graph / JSON to switch. */
function graphBody(graph, text, nodes) {
  return switchedBody("graph", "Graph", text, nodes, graphViews, () => graphDrawing(graph, nodes), []);
}

/**
 * The drawing of {@code graph} (readGraph's), laid out by editor-core.js: a box per node, its label and its kind,
 * a line per edge, dashed or ending with an arrow as the edge says, its label at its middle; a self-edge is a loop.
 * The SVG scrolls inside its box. Clicking a box, or Enter or Space on it, lists its facts beside the drawing and
 * marks its lines; the chosen box is kept across redraws.
 */
function graphDrawing(graph, nodes) {
  const layout = graphLayout(graph);
  const root = el("div", "graph-box");
  const scroll = el("div", "graph-scroll");
  const svg = svgEl("svg", { width: layout.width, height: layout.height,
    viewBox: "0 0 " + layout.width + " " + layout.height, role: "group",
    "aria-label": graph.nodes.length + " nodes, " + graph.edges.length + " edges" }, "graph");
  const facts = el("aside", "graph-facts");
  facts.setAttribute("aria-live", "polite");
  const lines = [];
  for (const e of layout.edges) {
    const line = svgEl("g", {}, "graph-edge" + (e.dashed ? " dashed" : ""));
    const d = e.loop
      ? "M " + e.x1 + " " + e.y1 + " C " + e.cx + " " + (e.y1 - 14) + ", " + e.cx + " " + (e.y2 + 14) + ", " + e.x2
        + " " + e.y2
      : "M " + e.x1 + " " + e.y1 + e.points.map((p) => " L " + p.x + " " + p.y).join("") + " L " + e.x2 + " " + e.y2;
    const title = svgEl("title");
    title.textContent = e.from + " → " + e.to + (e.label ? ": " + e.label : "");
    line.append(title, svgEl("path", { d }));
    if (e.arrow) {
      const tail = e.points.at(-1) || { x: e.x1, y: e.y1 };
      const from = e.loop ? [e.cx, e.y2 + 14] : [tail.x, tail.y];
      line.append(svgEl("polygon", { points: arrowHead(from[0], from[1], e.x2, e.y2) }, "graph-arrow"));
    }
    if (e.label) {
      const text = svgEl("text", { x: e.lx, y: e.ly }, "graph-label" + (e.loop ? " loop" : ""));
      text.textContent = e.label;
      line.append(text);
    }
    svg.append(line);
    lines.push({ edge: e, line });
  }
  const boxes = new Map();
  layout.nodes.forEach((b, i) => {
    const node = graph.nodes[i];
    const g = svgEl("g", { tabindex: 0, role: "button",
      "aria-label": node.label + (node.kind ? ", " + node.kind : "") }, "graph-node");
    const title = svgEl("title");
    title.textContent = node.label + (node.kind ? " (" + node.kind + ")" : "");
    const name = svgEl("text", { x: b.x + b.w / 2, y: b.y + (b.sub ? 18 : 26) });
    name.textContent = b.text;
    g.append(title, svgEl("rect", { x: b.x, y: b.y, width: b.w, height: b.h, rx: 6 }), name);
    if (b.sub) {
      const kind = svgEl("text", { x: b.x + b.w / 2, y: b.y + 34 }, "graph-kind");
      kind.textContent = b.sub;
      g.append(kind);
    }
    g.addEventListener("click", () => choose(node.id));
    g.addEventListener("keydown", (event) => {
      if (event.key !== "Enter" && event.key !== " ") return;
      event.preventDefault();
      choose(node.id);
    });
    svg.append(g);
    boxes.set(node.id, { node, g });
  });
  function choose(id) {
    graphChosen.set(nodes, id);
    for (const [key, box] of boxes) box.g.classList.toggle("chosen", key === id);
    for (const { edge, line } of lines) line.classList.toggle("near", edge.from === id || edge.to === id);
    const chosen = boxes.get(id);
    if (!chosen) {
      facts.replaceChildren(el("p", "graph-none", "Click a box to list its facts."));
      return;
    }
    const node = chosen.node;
    facts.replaceChildren(el("h3", null, node.label));
    if (node.kind) facts.append(el("p", "graph-kind-line", node.kind));
    if (!node.facts.length) {
      facts.append(el("p", "graph-none", "No facts."));
      return;
    }
    const list = el("dl");
    for (const [name, value] of node.facts) {
      const dt = el("dt");
      dt.textContent = name;
      const dd = el("dd");
      dd.textContent = value;
      list.append(dt, dd);
    }
    facts.append(list);
  }
  choose(graphChosen.get(nodes));
  scroll.append(svg);
  root.append(scroll, facts);
  return root;
}

// ------------------------------------------------------------------------------------------------ results

/** The class a result's state takes on the page: ok green, error red, running neutral. */
const STATE_CLASS = new Map([["ok", "ok"], ["error", "failed"], ["running", "running"]]);

/** The group of an action, or null: a blank group is none. */
const groupName = (action) => typeof action.group === "string" && action.group ? action.group : null;

/** A new fold state for the two viewers of a result: its body and its details. */
const freshNodes = () => ({ body: new Map(), details: new Map() });

/**
 * A result as the page keeps it (spec §2.2): its state, "ok", "error" or "running"; its line; the round trip the
 * page measured, in milliseconds, or null; the structured answer, or null; the time of the snapshot outcome it
 * reflects; the fold state of its viewers, by node path; whether its "Exchange" is open; whether it is the answer
 * of this page's own call, whose body the server's echo of that call keeps, and no later outcome.
 */
function outcome(state, summary, fields) {
  return { state, summary, millis: null, answer: null, time: null, nodes: freshNodes(), exchangeOpen: false,
    mine: false, ...fields };
}

/** The details of an answer, the JSON-RPC exchange for the MCP inspector, folded under "Exchange". */
function exchangeFold(details, result) {
  const exchange = el("details", "exchange");
  exchange.open = result.exchangeOpen;
  exchange.addEventListener("toggle", () => { result.exchangeOpen = exchange.open; });
  const shown = textOrJson(details, true, result.nodes.details);
  exchange.append(el("summary", null, "Exchange"), ...(shown.tools ? [shown.tools] : []), shown.view);
  return exchange;
}

/** What a result shows under its line in the panel's own bar: its body, with the viewer's tools, then its details. */
function resultOutput(result, actionId, panelId) {
  const answer = result.answer;
  const out = [];
  if (typeof answer.body === "string") {
    const body = answerBody(answer, result.nodes.body, actionId, panelId);
    if (body.tools) out.push(body.tools);
    out.push(body.view);
  }
  if (typeof answer.details === "string") out.push(exchangeFold(answer.details, result));
  return out;
}

/**
 * Where an action of the panel's own bar shows its results, as it always did: the line next to its button, the body
 * and the exchange under it. It keeps the last result for the life of the form; a new line over the same answer
 * leaves the body as it is.
 */
function inlineOutlet(actionId, panelId) {
  const message = el("span", "msg");
  const output = el("div", "result");
  let last = null;
  return {
    nodes: [message, output],
    current: () => last,
    publish(next) {
      const sameAnswer = last !== null && next.answer === last.answer;
      last = next;
      message.textContent = next.summary;
      message.className = "msg " + STATE_CLASS.get(next.state);
      if (!sameAnswer) output.replaceChildren(...(next.answer ? resultOutput(next, actionId, panelId) : []));
    },
  };
}

/** What the page says when its document carried no token: no action can be sent. */
const NO_TOKEN = "No token: reload the page.";

/** What the page says when the console, open to the network, has no secret configured: no action runs. */
const ACTIONS_OFF = "The dev console is open to the network: its actions are off until vidocq.devconsole.secret is "
  + "set.";

/** What the page says when the console, open to the network, wants its secret and the page has none yet. */
const NO_SECRET = "No secret: type the value of vidocq.devconsole.secret in the banner above.";

/**
 * A secret an HTTP header can carry: ISO-8859-1 characters only, all that fetch accepts in a header value (it throws
 * on any other, which the page would otherwise report as a console that did not answer).
 */
const LATIN_1 = /^[\u0000-ÿ]*$/;

/** What the page says when the secret typed holds a character a header cannot carry. */
const SECRET_NOT_LATIN_1 = "The secret must be ISO-8859-1 (Latin-1) text: an HTTP header carries nothing else. "
  + "Set vidocq.devconsole.secret to such a value.";

/**
 * The action token, read once from the page's own document, <meta name="vidocq-console-token">, which the console
 * writes in a dev launch on the loopback only; never from the snapshot, which carries none. The token is the JVM's,
 * so it outlives a dev reload; a page loaded before the JVM restarted is told to reload.
 */
const PAGE_TOKEN = (() => {
  const meta = document.querySelector('meta[name="vidocq-console-token"]');
  return meta && meta.content ? meta.content : null;
})();
const actionToken = () => PAGE_TOKEN;

/** What an action request carries: "token" on the loopback, "secret" or "off" on a console open to the network. */
const actionAccess = () => (page.snapshot && page.snapshot.console && page.snapshot.console.actionAccess) || "token";

/** Why no action can be sent yet, or null when the page holds the credential its console asks for. */
function noCredential() {
  const access = actionAccess();
  if (access === "off") return ACTIONS_OFF;
  if (access === "secret") {
    if (!page.secret) return NO_SECRET;
    return LATIN_1.test(page.secret) ? null : SECRET_NOT_LATIN_1;
  }
  return typeof actionToken() === "string" ? null : NO_TOKEN;
}

/**
 * Sends the action {@code actionId} of the panel with {@code body}, its arguments by name: a same-origin POST of
 * application/json with the token of the boot (ADR 0001), from a form or from a row of a table alike. What the console
 * answered is { state, summary, answered, answer, millis } (actionOutcome in editor-core.js); a page with no token or
 * a console that does not answer is an outcome in state "error" too.
 */
async function callAction(panelId, actionId, body) {
  const missing = noCredential();
  if (missing) return { state: "error", summary: missing, answered: false, millis: null };
  const access = actionAccess();
  const secret = page.secret;
  const token = actionToken();
  const started = performance.now();
  try {
    const response = await fetch("api/action/" + encodeURIComponent(panelId) + "/" + encodeURIComponent(actionId), {
      method: "POST",
      cache: "no-store",
      headers: access === "secret"
        ? { "Content-Type": "application/json", "X-Vidocq-Console-Secret": secret }
        : { "Content-Type": "application/json", "X-Vidocq-Console-Token": token },
      body: JSON.stringify(body),
    });
    if (access === "secret" && response.status === 403 && page.secret === secret) {
      page.secret = null;               // a wrong secret, or one changed by a reload: the banner asks again
      showSecretBanner(page.snapshot && page.snapshot.console);
    }
    const type = response.headers.get("Content-Type") || "";
    const answer = type.startsWith("application/json") ? await response.json() : { text: await response.text() };
    return { ...actionOutcome(response.status, answer), answer, millis: Math.round(performance.now() - started) };
  } catch (unreachable) {
    return { state: "error", summary: "the console did not answer", answered: false, millis: null };
  }
}

/**
 * The form of one action: its description, its fields, its button and inline confirmation. Where its results show
 * is {@code outlet}'s, { nodes, current(), publish(result) }: inlineOutlet for the panel's own bar, groupOutlet for a
 * group tab. A refusal, a network failure and an invalid field are results too, in state "error". A {@code folded}
 * form, for an action the rows of a table edit with, is one line under a fold named after the action, its description
 * on hover and a tick for its button.
 */
function actionRow(panelId, action, outlet, selection, folded) {
  const root = el("form", "action");
  root.noValidate = true;
  const described = typeof action.description === "string" && action.description;
  if (described && !folded) root.append(el("p", "action-desc", action.description));
  const fields = [];
  for (const argument of formArguments(action, selection ? selection.selector : null)) {
    const field = isObject(argument.schema) ? jsonField(argument, panelId) : stringField(argument);
    fields.push(field);
    root.append(field.root);
  }
  const go = folded ? iconButton("\u2713", "Apply", "act") : el("button", "act", action.label || action.id);
  go.type = "submit";
  const ask = el("span", "ask");
  ask.hidden = true;
  const yes = el("button", "act confirm", "Confirm");
  yes.type = "button";
  const no = el("button", null, "Cancel");
  no.type = "button";
  ask.append(el("span", "question", action.confirmation || ""), yes, no);
  root.append(go, ask, ...outlet.nodes);

  let sending = false;
  const kept = outlet.current();
  let shown = kept ? kept.time : null;   // the time of the snapshot outcome last shown; a newer one replaces it
  const busy = (on) => {
    for (const c of [go, yes, no]) c.disabled = on;
    for (const field of fields) field.disable(on);
  };
  const publish = (state, summary, more) => outlet.publish(outcome(state, summary, { time: shown, ...more }));
  const closeAsk = () => { ask.hidden = true; go.hidden = false; };

  async function send() {
    const missing = noCredential();
    if (missing) { publish("error", missing); return; }
    // Object.create(null): an argument named "__proto__" (a server-declared name like any other) must still reach
    // the request body as an own property, not be swallowed by the prototype's own accessor of that name.
    const body = Object.create(null);
    try {
      for (const field of fields) body[field.name] = field.value();
    } catch (invalid) {
      publish("error", invalid.message);
      return;
    }
    if (selection && takesChoice(action, selection.selector)) {
      const choice = selection.current();
      if (choice === null) {
        publish("error", "Nothing to run on: " + selection.selector.label + " has no choice.");
        return;
      }
      body[selection.selector.argument] = choice;
    }
    sending = true;
    busy(true);
    publish("running", "running…");
    try {
      const sent = await callAction(panelId, action.id, body);
      publish(sent.state, sent.summary, sent.answered ? { millis: sent.millis, answer: sent.answer, mine: true }
        : { millis: sent.millis });
    } finally {
      sending = false;
      busy(false);
    }
  }

  root.addEventListener("submit", (event) => {
    event.preventDefault();
    if (sending) return;
    if (action.confirmation) { go.hidden = true; ask.hidden = false; yes.focus(); return; }
    send();
  });
  yes.addEventListener("click", () => { closeAsk(); send(); });
  no.addEventListener("click", closeAsk);

  /**
   * Follows the snapshot: an action running elsewhere, or a newer outcome of it. The outcome of this page's own call
   * keeps its body, round trip, fold state and exchange; any other outcome replaces it without a body.
   */
  function update(now) {
    if (!now || sending) return;
    busy(!!now.running);
    const current = outlet.current();
    if (now.running) {
      if (!current || current.state !== "running") publish("running", "running…");
      shown = null;
      return;
    }
    const last = now.last;
    if (!last || typeof last.text !== "string" || last.time === shown) return;
    shown = last.time;
    const own = current && current.mine && current.state !== "running" ? current : null;
    const failed = !last.ok || last.error === true;
    outlet.publish(outcome(failed ? "error" : "ok",
      (last.ok ? "" : "failed: ") + last.text + " · " + clockTime(last.time),
      own ? { millis: own.millis, answer: own.answer, nodes: own.nodes, exchangeOpen: own.exchangeOpen, time: shown }
        : { time: shown }));
  }

  let laidOut = root;                     // what the panel lays out: the form, or the fold that holds it
  if (folded) {
    laidOut = el("details", "action-fold");
    const summary = el("summary", null, action.label || action.id);
    if (described) summary.title = action.description;
    laidOut.append(summary, root);
  }
  const row = {
    id: action.id,
    label: action.label || action.id,
    group: groupName(action),
    confirms: !!action.confirmation,
    text: [action.label, action.id, action.description].filter((t) => typeof t === "string").join(" ").toLowerCase(),
    root: laidOut,
    /** Shows the form; whoever lays the row out may replace it, as a group tab does to pick it in its combo. */
    reveal() {
      laidOut.hidden = false;
      if (folded) laidOut.open = true;
    },
    /** Whether the action is offered while {@code choice} is the panel's choice (offersChoice). */
    offers(choice) { return offersChoice(action, selection ? selection.selector : null, choice); },
    /** Fills the form with a replayed call's arguments, by name; sends nothing. */
    fill(values) {
      const choice = selection ? replayChoice(values, selection.selector, selection.choices) : null;
      if (choice !== null) selection.choose(choice);
      const shapes = isObject(values.$shape) ? values.$shape : null;
      for (const field of fields) if (Object.hasOwn(values, field.name)) field.fill(values[field.name], shapes);
      row.reveal();
      root.scrollIntoView({ block: "nearest" });
      go.focus();
    },
    update,
  };
  return row;
}

/**
 * A cell of a REPLAY_COLUMN column: "<action id> <JSON object of its arguments>", as a button that fills that
 * action's form with them. Nothing is sent: the user submits. null for a cell that is no such replay, or whose id is
 * no action of this panel: the table shows it as text, as a column that merely has that name expects.
 */
function replayButton(panelId, cell) {
  const space = typeof cell === "string" ? cell.indexOf(" ") : -1;
  if (space <= 0) return null;
  let values;
  try { values = JSON.parse(cell.slice(space + 1)); } catch (unreadable) { return null; }
  const row = actionRows.get(actionKey(panelId, cell.slice(0, space)));
  if (!row || !isObject(values)) return null;
  const button = el("button", "replay", "Replay");
  button.type = "button";
  button.title = "Fill the form of this action with these arguments";
  button.addEventListener("click", () => row.fill(values));
  return button;
}

/** The action id a REPLAY_COLUMN cell names, the text before its first space, or null. */
function replayTarget(cell) {
  const space = typeof cell === "string" ? cell.indexOf(" ") : -1;
  return space > 0 ? cell.slice(0, space) : null;
}

// ------------------------------------------------------------------------------------------------ a group tab

/**
 * Where an action of a group tab shows its results: the panel's page state, which keeps the last result of each
 * action across polls and redraws; {@code changed} redraws the result block when that action is the one on screen.
 */
function groupOutlet(state, actionId, changed) {
  return {
    nodes: [],
    current: () => state.results.get(actionId) || null,
    publish(next) {
      state.results.set(actionId, next);
      changed(actionId);
    },
  };
}

/**
 * The result of the selected action, apart from its form (spec §2.1): a header with the state in colour, the line,
 * the round trip the page measured and the viewer's tools, then the body, then the exchange folded under "Exchange".
 */
function resultBlock(result, actionId, panelId) {
  const block = el("section", "result-block");
  if (!result) {
    block.dataset.state = "none";
    block.append(el("p", "result-none", "No call yet"));
    return block;
  }
  block.dataset.state = result.state;
  const head = el("div", "result-head");
  const stateText = result.state === "running" ? "running…" : result.state;
  head.append(el("span", "result-state " + STATE_CLASS.get(result.state), stateText));
  if (result.summary !== stateText) head.append(el("span", "result-summary", result.summary));
  if (typeof result.millis === "number") head.append(el("span", "result-time", result.millis + " ms"));
  block.append(head);
  const answer = result.answer;
  if (answer && typeof answer.body === "string") {
    const body = answerBody(answer, result.nodes.body, actionId, panelId);
    if (body.tools) head.append(body.tools);
    block.append(body.view);
  }
  if (answer && typeof answer.details === "string") block.append(exchangeFold(answer.details, result));
  return block;
}

/**
 * The tab of one group (spec §2.1): a combo of its actions by label, in declaration order, with a text filter above
 * it past FILTER_FROM of them; the selected action's description and form; its result block; the group's history.
 * {@code rows} are the group's action rows, built once per panel structure with a groupOutlet: a form keeps what was
 * typed in while the combo shows another action. {@code open} shows this tab, for a Replay.
 */
function groupTab(panelId, name, rows, state, open) {
  const root = el("div", "subpanel");
  root.setAttribute("role", "tabpanel");
  root.setAttribute("aria-label", name);
  const picker = el("div", "action-picker");
  const combo = el("select", "action-select");
  combo.setAttribute("aria-label", name);
  let filter = null;
  if (rows.length > FILTER_FROM) {
    filter = el("input", "action-filter");
    filter.type = "search";
    filter.placeholder = "Filter " + rows.length + " actions";
    filter.autocomplete = "off";
    filter.spellcheck = false;
    picker.append(filter);
  }
  picker.append(combo);
  const formSlot = el("div", "action-slot");
  const resultSlot = el("div", "result-slot");
  resultSlot.setAttribute("aria-live", "polite");
  const historyBox = el("div", "history");
  const historyHolders = new Map();       // a holder per history table, by key, kept while the keys stay the same
  let historyKeys = null;
  root.append(picker, formSlot, resultSlot, historyBox);

  const byId = new Map(rows.map((row) => [row.id, row]));
  let selected = byId.has(state.chosen.get(name)) ? state.chosen.get(name) : rows[0].id;

  /** Lists the rows offered under the panel's choice whose text holds {@code words} in the combo, and returns them. */
  function options(words) {
    const shown = rows.filter((row) => row.offers(state.choice) && (words === "" || row.text.includes(words)));
    combo.replaceChildren(...shown.map((row) => {
      const option = el("option", null, row.label);
      option.value = row.id;
      return option;
    }));
    if (!shown.length) {
      const none = el("option", null, words === "" ? "no action for this choice" : "no action matches");
      none.value = "";
      none.disabled = true;
      combo.append(none);
    }
    return shown;
  }
  const showResult = () => resultSlot.replaceChildren(resultBlock(state.results.get(selected) || null, selected,
    panelId));
  function choose(id) {
    selected = id;
    state.chosen.set(name, id);
    combo.value = id;
    formSlot.replaceChildren(byId.get(id).root);
    showResult();
  }
  /**
   * Shows an offered row of {@code shown}: the selected one, else the one of the same label, as the same action of
   * another item of the panel's choice, else the first; nothing when none is offered.
   */
  function settle(shown) {
    const label = byId.get(selected).label;
    const next = shown.find((row) => row.id === selected) || shown.find((row) => row.label === label) || shown[0];
    if (next) {
      choose(next.id);
    } else {
      formSlot.replaceChildren();
      resultSlot.replaceChildren();
    }
  }

  combo.addEventListener("change", () => { if (byId.has(combo.value)) choose(combo.value); });
  if (filter) {
    filter.addEventListener("input", () => {
      const shown = options(filter.value.trim().toLowerCase());
      if (shown.length && !shown.some((row) => row.id === selected)) choose(shown[0].id);
      else combo.value = selected;
    });
  }
  for (const row of rows) {
    row.reveal = () => {
      if (filter && filter.value !== "") { filter.value = ""; options(""); }
      open();
      choose(row.id);
    };
  }
  settle(options(""));

  return {
    root,
    /** Lists the actions offered under the panel's choice again, after it changed. */
    offer() { settle(options(filter ? filter.value.trim().toLowerCase() : "")); },
    /** Redraws the result block when {@code actionId} is the action on screen. */
    changed(actionId) { if (actionId === selected) showResult(); },
    /**
     * Draws the history (spec §2.3): each of {@code tables}, { key, value } of the panel's tables with a replay
     * column, keeping the rows whose action {@code groupOf} places in this group; a row of an unknown action is
     * dropped.
     */
    update(tables, groupOf) {
      const keys = tables.map((table) => table.key).join("\u0000");
      if (keys !== historyKeys) {
        historyKeys = keys;
        historyHolders.clear();
        historyBox.replaceChildren();
        for (const { key } of tables) {
          const holder = el("div");
          historyHolders.set(key, holder);
          historyBox.append(el("h4", "table-key", label(key)), holder);
        }
      }
      for (const { key, value } of tables) {
        const holder = historyHolders.get(key);
        if (value.kind === "table") drawSampleTable(holder, value, panelId, (id) => groupOf.get(id) === name);
        else redrawTable(holder, el("p", "absent", value.reason || "not available"));
      }
    },
  };
}

/** The key, values and href of a line of the report: a line that points somewhere ends with {href}. */
function splitLine(line) {
  const last = line[line.length - 1];
  if (last !== null && typeof last === "object") {
    return {key: line[0], values: line.slice(1, -1), href: last.href};
  }
  return {key: line[0], values: line.slice(1), href: null};
}

/** A value of the report: a secret reads as whether it is configured, never more; a link opens a new tab. */
function factCell(values, href) {
  const td = el("td");
  const text = values.join(", ");
  if (values.length === 1 && (text === "configured" || text === "not configured")) {
    td.append(el("span", text === "configured" ? "secret" : "secret no", text));
  } else if (href) {
    td.append(linkTo(href, text));
  } else {
    td.textContent = text;
  }
  return td;
}

/**
 * The lines of a section of the report: rows with a key as a key/value table, lines without one, the cells of a
 * table, as a table with {@code heads} for columns when the page knows them.
 */
function linesBlock(lines, heads) {
  const out = [];
  let kv = null, ext = null;
  for (const line of lines || []) {
    const {key, values, href} = splitLine(line);
    if (key !== null && key !== undefined) {
      ext = null;
      if (!kv) { kv = el("table", "kv"); out.push(kv); }
      const tr = el("tr");
      tr.append(el("td", null, key), factCell(values, href));
      kv.append(tr);
    } else {
      kv = null;
      if (!ext) {
        ext = el("table", "ext");
        if (heads) {
          const tr = el("tr");
          for (const h of heads) tr.append(el("th", null, h));
          ext.append(tr);
        }
        const scroll = el("div", "scroll");
        scroll.append(ext);
        out.push(scroll);
      }
      const tr = el("tr");
      for (const cell of values) {
        // A route that can be opened as it is: its URL cell is the link.
        if (href && cell === href) {
          const td = el("td");
          td.append(linkTo(href, cell));
          tr.append(td);
        } else {
          tr.append(el("td", /^\d+$/.test(cell) ? "n" : null, cell));
        }
      }
      ext.append(tr);
    }
  }
  return out;
}

function anomalyBox(anomaly) {
  const box = el("div", "anom");
  box.append(el("div", "code", (anomaly.code || "") + (anomaly.source ? " · " + anomaly.source : "")));
  if (anomaly.message) box.append(el("p", null, anomaly.message));
  if (anomaly.hint) box.append(el("p", "hint", anomaly.hint));
  return box;
}

function anomaliesOf(panelId, snapshot) {
  return ((snapshot.startup && snapshot.startup.anomalies) || []).filter((a) => a.source === panelId);
}

function panelHead(title, source) {
  const h = el("div", "panel-head");
  h.append(el("h2", null, title), el("span", "src", source));
  return h;
}

const plural = (n, one, many) => n + " " + (n === 1 ? one : many);

// ------------------------------------------------------------------------------------------------ the startup panel

function startupView(snapshot) {
  panelArea.append(panelHead("Startup", "the startup report · boot " + snapshot.console.boot));
  const report = snapshot.startup;
  if (!report) {
    panelArea.append(el("p", "summary", "booting… The report is written once every extension has started; this "
      + "tab shows it on the next poll that finds it."));
    return { update() {} };
  }
  panelArea.append(el("p", "summary", "Launch mode " + report.launchMode
    + (report.launchReason ? ", resolved from " + report.launchReason : "")
    + ". The console keeps the report of this boot in its detailed form, whatever the log carried."));

  const anomalies = el("section", "block");
  anomalies.append(el("h3", null, "Anomalies"));
  if (report.anomalies && report.anomalies.length) {
    const list = el("div", "anoms");
    list.append(...report.anomalies.map(anomalyBox));
    anomalies.append(list);
    if (report.truncated) anomalies.append(el("p", "note", "The snapshot carries the first anomalies only."));
  } else {
    anomalies.append(el("p", "none", "None."));
  }
  panelArea.append(anomalies);

  for (const section of report.sections || []) {
    const core = CORE_SECTIONS.get(section.id);
    const block = el("section", "block");
    const h3 = el("h3", null, core || section.headline || section.id);
    const sub = !core ? section.id : HEADLINE_REPEATS_ROWS.has(section.id) ? null : section.headline;
    if (sub) h3.append(el("span", "sub", sub));
    block.append(h3);
    if (section.summary && section.summary !== section.headline) block.append(el("p", "summary", section.summary));
    block.append(...linesBlock(section.lines, core ? TABLE_HEADS.get(section.id) : null));
    if (section.truncated) block.append(el("p", "note", "The snapshot carries the first lines only."));
    panelArea.append(block);
  }

  if (report.text) {
    const full = el("section", "block");
    full.append(el("h3", null, "Full report"));
    const actions = el("div", "row-actions");
    const copy = el("button", null, "Copy report");
    copy.type = "button";
    const message = el("span", "msg", "The report of this boot, in its detailed form.");
    actions.append(copy, message);
    const pre = el("pre", "report", report.text);
    copy.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(pre.textContent);
        message.textContent = "Copied.";
      } catch (refused) {
        const range = document.createRange();
        range.selectNodeContents(pre);
        const selection = window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        message.textContent = "Selected: press ⌘C or Ctrl+C to copy.";
      }
    });
    full.append(actions, pre);
    panelArea.append(full);
  }
  return { update() {} };
}

// ------------------------------------------------------------------------------------------------ a panel

/** What decides the layout of a panel: its values and groups. A change draws the panel again. */
function structure(panel) {
  const sample = panel.sample;
  // the actions a panel offers draw their buttons once: a change of them draws the panel again
  // and so do the actions the rows of its edit columns reach, which leave its bar
  const reached = rowActions(panel.sample);
  const acts = Array.isArray(panel.actions)
    ? "#" + panel.actions.map((a) => a.id + "@" + (groupName(a) || "")).join(",") + "~" + reached.edits.join(",")
      + "/" + reached.undos.join(",") : "";
  if (!sample) return "facts" + acts;
  if (sample.error) return "error" + acts;
  const keys = (values) => (values || []).map((v) => v.key + (v.kind === "table" ? "#" : "")).join(",");
  return keys(sample.values) + "|" + (sample.groups || []).map((g) => g.name + ":" + keys(g.values)).join("|")
    + acts;
}

/** A scope of a sample, the panel's own or a group's: its tiles, its tables and the charts that apply to it. */
function scopeView(container, panel, group, values, charts) {
  const tilesBox = el("div", "tiles");
  const tables = el("div");
  const chartsBox = el("div", "charts");
  const tiles = new Map();
  const tableBoxes = new Map();
  for (const value of values) {
    if (value.kind === "table") {
      const holder = el("div");
      tables.append(el("h4", "table-key", label(value.key)), holder);
      tableBoxes.set(value.key, holder);
    } else {
      const t = tile(value.key);
      tiles.set(value.key, t);
      tilesBox.append(t.root);
    }
  }
  const keys = new Set(values.map((v) => v.key));
  const boxes = charts.filter((chart) => chart.series.some((s) => keys.has(s.key))).map(chartBox);
  chartsBox.append(...boxes.map((b) => b.box));
  if (tiles.size) container.append(tilesBox);
  if (tableBoxes.size) container.append(tables);
  if (boxes.length) container.append(chartsBox);
  return {
    update(current, snapshot) {
      for (const value of current || []) {
        const t = tiles.get(value.key);
        if (t) setTile(t, value, previous(panel.id, group, value.key));
        const holder = tableBoxes.get(value.key);
        if (holder && value.kind === "table") drawSampleTable(holder, value, panel.id, null);
        else if (holder) redrawTable(holder, el("p", "absent", value.reason || "not available"));
      }
      for (const box of boxes) drawChart(box, panel.id, group, snapshot.console.time, pollMillis(snapshot));
    },
  };
}

function panelView(panel, snapshot) {
  panelArea.append(panelHead(panel.title || panel.id, panel.id + (panel.live ? " · live" : " · boot facts only")));
  const state = panelState(panel.id);
  const actions = Array.isArray(panel.actions) ? panel.actions : [];
  // a result is kept for as long as its action exists: a dev reload that removes the action forgets it (spec §4)
  // (not while a dev reload has withdrawn every action: the next boot brings the surviving ones back)
  if (actions.length) for (const id of [...state.results.keys()]) if (!actions.some((a) => a.id === id)) {
    state.results.delete(id);
  }
  // The one choice above the sub-tabs, among the sample's groups: Monitoring shows the chosen group alone, and every
  // action that declares the selector's argument receives the choice instead of a field.
  const selector = selectorOf(panel);
  const choices = selector ? choicesOf(panel) : [];
  const cards = new Map();                // the group cards, by name, which the choice shows or hides
  const groupTabs = new Map();
  let loose = null;                       // the bar of the actions of no group
  let picker = null;
  // a change of the choice lists again the actions each tab and the bar offer (offersChoice)
  const choose = (value) => {
    state.choice = value;
    store(CHOICE_KEY + panel.id, value);
    if (picker) picker.value = value;
    for (const [name, card] of cards) card.hidden = name !== value;
    for (const tab of groupTabs.values()) tab.offer();
    if (loose) loose.apply();
  };
  const selection = choices.length ? { selector, choices, current: () => state.choice, choose } : null;
  if (selection) {
    state.choice = pickChoice(choices, state.choice);
    const bar = el("div", "choice");
    const label = el("label", null, selector.label);
    picker = el("select", "action-select");
    for (const name of choices) {
      const option = el("option", null, name);
      option.value = name;
      picker.append(option);
    }
    picker.value = state.choice;
    picker.addEventListener("change", () => choose(picker.value));
    label.append(picker);
    bar.append(label);
    panelArea.append(bar);
  }
  for (const key of [...actionRows.keys()]) if (key.startsWith(panel.id + "\u0000")) actionRows.delete(key);
  openEdit = null;                        // an edit belongs to the tables drawn before
  // the actions the rows of an edit column reach: the bar folds the one they edit with, and leaves out their resets
  const reached = rowActions(panel.sample);
  const rows = actions.map((action) => {
    const group = groupName(action);
    const outlet = group === null ? inlineOutlet(action.id, panel.id) : groupOutlet(state, action.id, (id) => {
      const tab = groupTabs.get(group);
      if (tab) tab.changed(id);
    });
    const row = actionRow(panel.id, action, outlet, selection, group === null && reached.edits.includes(action.id));
    actionRows.set(actionKey(panel.id, row.id), row);
    return row;
  });
  const inBar = (row) => !row.group && !(reached.undos.includes(row.id) && !reached.edits.includes(row.id));
  const byGroup = new Map();              // the grouped rows, by group in order of first appearance
  for (const row of rows) {
    if (!row.group) continue;
    if (!byGroup.has(row.group)) byGroup.set(row.group, []);
    byGroup.get(row.group).push(row);
  }
  const groupOf = new Map(rows.filter((row) => row.group).map((row) => [row.id, row.group]));

  // Monitoring: everything the panel shows but its grouped actions and its replay tables. With no grouped action, the
  // panel itself, drawn as it always was.
  const box = byGroup.size ? el("div", "subpanel") : panelArea;
  if (byGroup.size) {
    if (!byGroup.has(state.tab)) state.tab = MONITORING;
    box.setAttribute("role", "tabpanel");
    box.setAttribute("aria-label", "Monitoring");
    const strip = el("div", "subtabs");
    strip.setAttribute("role", "tablist");
    strip.setAttribute("aria-label", (panel.title || panel.id) + " views");
    const bodies = new Map([[MONITORING, box]]);
    const buttons = [];
    const openTab = (id) => {
      state.tab = id;
      store(SUBTAB_KEY + panel.id, id);
      for (const [tabId, body] of bodies) body.hidden = tabId !== id;
      for (const b of buttons) {
        const on = b.dataset.tab === id;
        b.setAttribute("aria-selected", String(on));
        b.tabIndex = on ? 0 : -1;
      }
    };
    for (const [id, title] of [[MONITORING, "Monitoring"], ...[...byGroup.keys()].map((g) => [g, g])]) {
      const b = el("button", "subtab", title);
      b.type = "button";
      b.setAttribute("role", "tab");
      b.dataset.tab = id;
      b.addEventListener("click", () => openTab(id));
      buttons.push(b);
    }
    strip.append(...buttons);
    strip.addEventListener("keydown", (event) => {
      const at = buttons.indexOf(document.activeElement);
      if (at < 0) return;
      const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key];
      if (!step) return;
      event.preventDefault();
      const next = buttons[(at + step + buttons.length) % buttons.length];
      openTab(next.dataset.tab);
      next.focus();
    });
    panelArea.append(strip, box);
    for (const [name, groupRows] of byGroup) {
      const tab = groupTab(panel.id, name, groupRows, state, () => openTab(name));
      groupTabs.set(name, tab);
      bodies.set(name, tab.root);
      panelArea.append(tab.root);
    }
    openTab(state.tab);
  }

  if (panel.summary) box.append(el("p", "summary", panel.summary));
  const opens = openButtons(panel.lines);
  if (opens) box.append(opens);
  loose = actionsBar(rows.filter(inBar), (row) => row.offers(state.choice));
  if (loose) box.append(loose.bar);
  const anomalies = anomaliesOf(panel.id, snapshot);
  if (anomalies.length) {
    const list = el("div", "anoms");
    list.append(...anomalies.map(anomalyBox));
    box.append(list);
  }
  const flags = el("div", "flags");
  const failure = el("div", "anom crit");
  failure.hidden = true;
  box.append(failure, flags);

  const sample = panel.sample && !panel.sample.error ? panel.sample : null;
  const groups = sample ? sample.groups || [] : [];
  const charts = panel.charts || [];
  // the tables with a replay column, [scope, key], move to the group tabs (spec §2.3)
  const replayTables = [];
  if (byGroup.size && sample) {
    for (const [scope, values] of [["", sample.values || []], ...groups.map((g) => [g.name, g.values || []])]) {
      for (const v of values) {
        if (v.kind === "table" && Array.isArray(v.columns) && v.columns.includes(REPLAY_COLUMN)) {
          replayTables.push([scope, v.key]);
        }
      }
    }
  }
  const staying = (scope, values) => values.filter((v) => !replayTables.some(([s, k]) => s === scope && k === v.key));
  const scopes = [];
  if (sample) scopes.push(["", scopeView(box, panel, "", staying("", sample.values || []), charts)]);

  // the boot facts of a group are the lines whose key is its name, or starts with it: "@Default size"
  const lines = panel.lines || [];
  const claimed = new Set();
  const byLength = [...groups].sort((a, b) => b.name.length - a.name.length);
  const factsOf = new Map(groups.map((g) => [g.name, { kind: null, lines: [] }]));
  lines.forEach((line, i) => {
    const key = line[0];
    if (typeof key !== "string") return;
    for (const g of byLength) {
      if (key === g.name && line.length > 1) {
        factsOf.get(g.name).kind = splitLine(line).values.join(", ");
        claimed.add(i);
        return;
      }
      if (key.startsWith(g.name + " ")) {
        factsOf.get(g.name).lines.push([key.slice(g.name.length + 1), ...line.slice(1)]);
        claimed.add(i);
        return;
      }
    }
  });

  groups.forEach((group, index) => {
    const card = el("article", "group");
    if (selection) {
      cards.set(group.name, card);
      card.hidden = group.name !== state.choice;
    }
    const gh = el("div", "group-head");
    gh.append(el("h3", null, group.name));
    const facts = factsOf.get(group.name);
    if (facts.kind) gh.append(el("span", "kind", facts.kind));
    card.append(gh);
    scopes.push([group.name, scopeView(card, panel, group.name, staying(group.name, group.values || []), charts)]);
    if (facts.lines.length) {
      const id = panel.id + "\u0000" + group.name;
      const details = el("details");
      const first = selection ? group.name === state.choice : index === 0;
      details.open = page.openGroups.has(id) || (first && !page.closedGroups.has(id));
      details.addEventListener("toggle", () => {
        if (details.open) { page.openGroups.add(id); page.closedGroups.delete(id); }
        else { page.closedGroups.add(id); page.openGroups.delete(id); }
      });
      details.append(el("summary", null, "Boot facts"), ...linesBlock(facts.lines, null));
      card.append(details);
    }
    box.append(card);
  });

  const rest = lines.filter((line, i) => !claimed.has(i));
  if (rest.length) {
    const block = el("section", "block");
    block.append(el("h3", null, "Boot facts"), ...linesBlock(rest, null));
    if (panel.truncated) block.append(el("p", "note", "The snapshot carries the first lines only."));
    box.append(block);
  }

  return {
    update(current) {
      const now = current.panels.find((p) => p.id === panel.id);
      if (!now) return;
      const nowActions = Array.isArray(now.actions) ? now.actions : [];
      for (const row of rows) row.update(nowActions.find((a) => a.id === row.id));
      const s = now.sample;
      failure.hidden = !(s && s.error);
      if (s && s.error) {
        failure.replaceChildren(el("div", "code", "sample failed · " + s.error),
          el("p", null, "The panel's sample() threw " + s.error + ": its live values are missing from this poll, "
            + "its boot facts stay. The console logged VIDOCQ-DEVC-005 once and asks the panel again on every poll."));
      }
      flags.replaceChildren();
      if (s && s.slow) flags.append(el("span", "chip warn", "slow sample: " + duration(s.nanos)));
      if (s && s.truncated) flags.append(el("span", "chip", "some values dropped: past the console's limits"));
      if (!s || s.error) return;
      const values = new Map([["", s.values], ...(s.groups || []).map((g) => [g.name, g.values])]);
      for (const [name, scope] of scopes) scope.update(values.get(name), current);
      if (!groupTabs.size) return;
      const tables = replayTables
        .map(([scope, key]) => ({ key, value: (values.get(scope) || []).find((v) => v.key === key) }))
        .filter((table) => table.value);
      for (const tab of groupTabs.values()) tab.update(tables, groupOf);
    },
  };
}

// ------------------------------------------------------------------------------------------------ the page

function pollMillis(snapshot) {
  const millis = snapshot && snapshot.console && snapshot.console.pollMillis;
  return typeof millis === "number" && millis >= 250 && millis <= 60_000 ? millis : 1000;
}

function tabItems(snapshot) {
  const items = [{ id: STARTUP, title: "Startup", chip: startupChip(snapshot) }];
  for (const panel of snapshot.panels || []) {
    items.push({ id: panel.id, title: panel.title || panel.id, chip: panelChip(panel, snapshot) });
  }
  return items;
}

function startupChip(snapshot) {
  if (!snapshot.startup) return ["booting", ""];
  const n = (snapshot.startup.anomalies || []).length;
  return n ? [plural(n, "anomaly", "anomalies"), "warn"] : null;
}

function panelChip(panel, snapshot) {
  if (panel.sample && panel.sample.error) return ["failed", "crit"];
  const n = anomaliesOf(panel.id, snapshot).length;
  if (n) return [plural(n, "anomaly", "anomalies"), "warn"];
  return panel.live ? null : ["facts", ""];
}

function renderTabs(items) {
  const key = JSON.stringify([items, page.selected]);
  if (key === page.tabsKey) return;
  page.tabsKey = key;
  const focused = document.activeElement && document.activeElement.classList.contains("tab")
    ? document.activeElement.dataset.panel : null;
  tabs.replaceChildren(...items.map((item) => {
    const tab = el("button", "tab", item.title);
    tab.type = "button";
    tab.setAttribute("role", "tab");
    tab.dataset.panel = item.id;
    tab.setAttribute("aria-selected", String(item.id === page.selected));
    tab.tabIndex = item.id === page.selected ? 0 : -1;
    if (item.chip) tab.append(el("span", "chip " + item.chip[1], item.chip[0]));
    return tab;
  }));
  if (focused) {
    const again = [...tabs.children].find((t) => t.dataset.panel === focused);
    if (again) again.focus();
  }
}

/**
 * The banner of a console open to the network (console.actionAccess, ADR 0001 amendment 3): with "off", that its
 * actions are off until vidocq.devconsole.secret is set; with "secret", a field that asks for that secret once, until
 * the page holds it or an action is refused for it. Hidden on the loopback, where the token of the snapshot is enough.
 */
function showSecretBanner(c) {
  const access = c ? c.actionAccess : null;
  const banner = $("secret-banner");
  const note = $("secret-note");
  if (access === "off") {
    note.textContent = ACTIONS_OFF;
    $("secret-ask").hidden = true;
    banner.hidden = false;
  } else if (access === "secret" && !page.secret) {
    note.textContent = "The dev console is open to the network: type the value of vidocq.devconsole.secret to run "
      + "its actions.";
    $("secret-ask").hidden = false;
    banner.hidden = false;
  } else {
    banner.hidden = true;
  }
}

function render() {
  const snapshot = page.snapshot;
  if (!snapshot) return;
  const c = snapshot.console;
  $("url").textContent = c.url || "";
  $("version").textContent = c.vidocq ? "Vidocq " + c.vidocq : "";
  const banner = $("port-banner");
  const taken = c.portTaken;
  if (taken && Number.isInteger(taken.configured) && Number.isInteger(taken.bound)) {
    banner.replaceChildren("Port ", el("b", null, taken.configured), " was taken: the console listens on port ",
      el("b", null, taken.bound), " instead. Free port " + taken.configured + ", or set vidocq.devconsole.port to "
      + "another port, 0 for any free one.");
    banner.hidden = false;
  } else {
    banner.hidden = true;
  }
  showSecretBanner(c);

  const items = tabItems(snapshot);
  if (!items.some((item) => item.id === page.selected)) page.selected = STARTUP;
  renderTabs(items);

  const panel = (snapshot.panels || []).find((p) => p.id === page.selected);
  const key = [page.boot, page.selected, panel ? structure(panel) : snapshot.state].join("\u0000");
  if (!page.view || page.view.key !== key) {
    panelArea.replaceChildren();
    page.view = panel ? panelView(panel, snapshot) : startupView(snapshot);
    page.view.key = key;
    panelArea.classList.remove("stale", "unreachable");
  }
  page.view.update(snapshot);
}

function showState() {
  const failing = page.failingSince !== 0;
  const unreachable = failing && Date.now() - page.failingSince >= FAST_RETRY_FOR_MILLIS;
  const snapshot = page.snapshot;
  let s, text;
  if (page.paused) {
    s = "paused"; text = "paused";
  } else if (unreachable) {
    s = "unreachable"; text = "unreachable · retrying every 5 s";
  } else if (failing) {
    s = "reloading"; text = "reloading… · retrying every 1 s";
  } else if (!snapshot) {
    s = "connecting"; text = "connecting…";
  } else {
    s = "ready";
    text = (snapshot.state === "booting" ? "booting" : "ready") + " · polling every "
      + Number((pollMillis(snapshot) / 1000).toFixed(2)) + " s";
  }
  $("state").dataset.s = s;
  $("state-text").textContent = text;
  const pause = $("pause");
  pause.textContent = page.paused ? "Resume" : "Pause";
  pause.setAttribute("aria-pressed", String(page.paused));

  panelArea.classList.toggle("stale", failing);
  panelArea.classList.toggle("unreachable", unreachable);
  const veil = panelArea.querySelector(":scope > .reloading-veil");
  if (veil) veil.remove();
  if (failing) {
    const v = el("div", "reloading-veil");
    v.append(el("span", null, unreachable ? "unreachable: the application does not answer"
      : "reloading… the application is restarting"));
    panelArea.append(v);
  }
}

function received(snapshot) {
  const known = snapshot.console.boot === page.boot;
  if (!known) {
    history.clear();                       // a new boot: its history starts again, its boot facts are drawn again
    rowNotes.clear();                      // and what a row's edit or reset said was about the boot before
    page.since = -1;
    page.boot = snapshot.console.boot;
    page.view = null;
  }
  // This document answered a ?since= from the previous boot, so it carries an arbitrary tail of the new one's ring.
  // Dropping it costs one poll and buys the whole ring on the next, asked for with no since at all.
  if (known) record(snapshot);
  page.snapshot = snapshot;
  render();
}

function schedule(delay) {
  clearTimeout(page.timer);
  page.timer = 0;
  if (page.paused || document.hidden) return;
  page.timer = setTimeout(poll, delay);
}

async function poll() {
  page.timer = 0;
  if (page.inFlight || page.paused || document.hidden) return;
  page.inFlight = true;
  let snapshot = null;
  try {
    // Ask only for the points this page does not have. After a spell hidden, that is every point it missed.
    const url = page.since > 0 ? "api/snapshot?since=" + page.since : "api/snapshot";
    const response = await fetch(url, {
      cache: "no-store",
      headers: { Accept: "application/json" },
      signal: AbortSignal.timeout ? AbortSignal.timeout(REQUEST_TIMEOUT_MILLIS) : undefined,
    });
    if (!response.ok) throw new Error("status " + response.status);
    const body = await response.json();
    if (body && typeof body === "object" && body.console && Array.isArray(body.panels)) snapshot = body;
  } catch (unreachable) {
    snapshot = null;
  } finally {
    page.inFlight = false;
  }
  if (snapshot) {
    page.failingSince = 0;
    try {
      received(snapshot);
    } catch (bug) {
      console.error("Vidocq dev console: this snapshot could not be drawn", bug);
    }
  } else if (!page.failingSince) {
    page.failingSince = Date.now();
  }
  showState();
  const failingFor = page.failingSince ? Date.now() - page.failingSince : 0;
  schedule(!page.failingSince ? pollMillis(page.snapshot)
    : failingFor < FAST_RETRY_FOR_MILLIS ? FAST_RETRY_MILLIS : SLOW_RETRY_MILLIS);
}

function select(id) {
  if (id === page.selected) return;
  page.selected = id;
  store(PANEL_KEY, id);
  page.view = null;
  render();
  showState();
}

tabs.addEventListener("click", (event) => {
  const tab = event.target.closest(".tab");
  if (tab) select(tab.dataset.panel);
});
tabs.addEventListener("keydown", (event) => {
  const all = [...tabs.querySelectorAll(".tab")];
  const at = all.indexOf(document.activeElement);
  if (at < 0) return;
  const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key];
  if (!step) return;
  event.preventDefault();
  const next = all[(at + step + all.length) % all.length];
  select(next.dataset.panel);
  const again = [...tabs.querySelectorAll(".tab")].find((t) => t.dataset.panel === next.dataset.panel);
  if (again) again.focus();
});
$("secret-banner").addEventListener("submit", (event) => {
  event.preventDefault();
  const field = $("secret-field");
  if (field.value && !LATIN_1.test(field.value)) {
    $("secret-note").textContent = SECRET_NOT_LATIN_1;   // kept out of page.secret: fetch would throw on it
    return;
  }
  page.secret = field.value || null;  // kept by this page only, never stored nor sent anywhere but to an action
  field.value = "";
  showSecretBanner(page.snapshot && page.snapshot.console);
});
$("pause").addEventListener("click", () => {
  page.paused = !page.paused;
  store(PAUSED_KEY, String(page.paused));
  showState();
  schedule(0);
});
document.addEventListener("visibilitychange", () => {
  if (document.hidden) clearTimeout(page.timer);
  else schedule(0);
});
let resizing = 0;
window.addEventListener("resize", () => {
  clearTimeout(resizing);
  resizing = setTimeout(() => { if (page.view && page.snapshot) page.view.update(page.snapshot); }, 150);
});

panelArea.replaceChildren(el("p", "summary", "Connecting to the console…"));
showState();
schedule(0);
