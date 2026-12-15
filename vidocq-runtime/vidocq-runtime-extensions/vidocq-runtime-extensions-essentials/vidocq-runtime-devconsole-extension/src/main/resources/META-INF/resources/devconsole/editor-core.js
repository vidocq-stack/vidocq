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

// The dev console's code editor, its pure half: the languages and the smart keystrokes. It never touches the page, so
// that it runs in GraalJS for the tests (EditorCoreTest) exactly as it runs in the browser; editor.js draws what it
// computes.
//
// - A language is { id, tokenize(text, data), diagnose(text, data), complete(text, caret, data), format(text, data),
//   pairs }. Every offset is a UTF-16 offset into the text, as a textarea counts them.
// - jsonLanguage reads JSON, its data being the JSON Schema of the value: the first syntax error, then what the
//   schema says at every depth, following properties, items, additionalProperties and a local $ref, never anyOf,
//   oneOf, allOf, not or patternProperties. A schema, however odd, never makes it throw: it checks less.
// - queryLanguage() reads a query (JDQL), its data being the language a panel publishes: a dialect and a vocabulary
//   of targets and their attributes. It colours, completes and checks names, never the grammar, which the server
//   judges; parameters() is the JSON Schema of the query's named parameters. Odd data reads as none. A dialect with
//   aliases is SQL's (SQL spec §3): several targets, their aliases, quoted identifiers, comments, sub-queries left
//   unchecked; JDQL declares none of it.
// - keystroke() is the edit a key makes, or null to let the browser type it.

/** One level of indentation, as the formatter and the Tab key write it. */
export const INDENT = "  ";

/** An example of each string format the editor knows, which the generated form also shows as a placeholder. */
export const FORMAT_EXAMPLES = new Map([["date", "2026-09-30"], ["time", "14:30:00"],
  ["date-time", "2026-09-30T14:30:00"], ["uuid", "123e4567-e89b-12d3-a456-426614174000"]]);

const PUNCT = "{}[]:,";
const NUMBER = /^-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?$/;
const LITERALS = new Map([["true", true], ["false", false], ["null", null]]);

const isBlank = (c) => c === " " || c === "\t" || c === "\n" || c === "\r";
const isObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
/** Whether {@code t} is a string, a JSON key, or a quoted name of a query, whose quotes pair as a string's do. */
const isStringToken = (t) => t.kind === "string" || t.kind === "key" || t.quoted === true;

// ------------------------------------------------------------------------------------------------ tokens

/**
 * The tokens of {@code text}, in order, covering every character that is not blank: key (a string followed by ":"),
 * string, number, literal (true, false, null), punct ({ } [ ] : ,), and invalid for any other run of characters up to
 * the next blank, punctuation or quote. A string with no closing quote runs to the end of its line.
 */
function lex(text) {
  const tokens = [];
  const n = text.length;
  let i = 0;
  while (i < n) {
    const c = text[i];
    if (isBlank(c)) {
      i++;
      continue;
    }
    if (PUNCT.includes(c)) {
      tokens.push({ from: i, to: i + 1, kind: "punct" });
      i++;
      continue;
    }
    let j = i + 1;
    if (c === "\"") {
      while (j < n) {
        const d = text[j];
        if (d === "\n" || d === "\r") break;
        j++;
        if (d === "\"") break;
        if (d === "\\" && j < n && text[j] !== "\n" && text[j] !== "\r") j++;
      }
      tokens.push({ from: i, to: j, kind: "string" });
    } else {
      while (j < n && !isBlank(text[j]) && !PUNCT.includes(text[j]) && text[j] !== "\"") j++;
      const word = text.slice(i, j);
      tokens.push({ from: i, to: j, kind: NUMBER.test(word) ? "number" : LITERALS.has(word) ? "literal" : "invalid" });
    }
    i = j;
  }
  for (let k = 0; k + 1 < tokens.length; k++) {
    if (tokens[k].kind === "string" && punctAt(text, tokens[k + 1]) === ":") tokens[k].kind = "key";
  }
  return tokens;
}

/** The punctuation character of token {@code t}, or null when it is none. */
const punctAt = (text, t) => t !== undefined && t.kind === "punct" ? text[t.from] : null;

/**
 * Whether the string token {@code t} ends with its closing quote, the quote it opens with: in JSON ("), an escaped
 * quote is no closing one; in a query (the dialect's quote, ' in JDQL, and a quoted name's), a doubled one is none.
 */
function isClosed(text, t) {
  const quote = text[t.from];
  if (t.to - t.from < 2 || text[t.to - 1] !== quote) return false;
  if (quote !== "\"" || t.quoted === true) {
    let quotes = 0;
    for (let i = t.to - 1; i > t.from && text[i] === quote; i--) quotes++;
    return quotes % 2 === 1;
  }
  let backslashes = 0;
  for (let i = t.to - 2; i > t.from && text[i] === "\\"; i--) backslashes++;
  return backslashes % 2 === 0;
}

// ------------------------------------------------------------------------------------------------ syntax

/** The value of the string token {@code t}, or undefined when it is unterminated or holds an invalid escape. */
function stringValue(text, t) {
  if (!isClosed(text, t)) return undefined;
  try {
    return JSON.parse(text.slice(t.from, t.to));
  } catch (invalid) {
    return undefined;
  }
}

/**
 * {@code text} parsed from its {@code tokens}: { value, error }, value a tree of nodes that keep their offsets
 * ({ kind: "object", from, to, members: [{ key, keyFrom, keyTo, value }] }, { kind: "array", from, to, items },
 * { kind: "string" | "number" | "literal", from, to, value }), error the first syntax error, or null. The parser
 * keeps its own stack, so that a deeply nested text never exhausts the engine's. An error at the end of the text is
 * empty: from and to are both its length.
 */
function parse(text, tokens) {
  const end = text.length;
  const stack = [];
  let root;
  let k = 0;
  const fail = (t, message) => ({ value: null, error: { from: t ? t.from : end, to: t ? t.to : end,
    severity: "error", message } });
  const attach = (node) => {
    const top = stack[stack.length - 1];
    if (!top) {
      root = node;
    } else if (top.kind === "object") {
      top.members.push({ key: top.key, keyFrom: top.keyFrom, keyTo: top.keyTo, value: node });
      top.expect = "comma";
    } else {
      top.items.push(node);
      top.expect = "comma";
    }
  };
  const close = (container, t) => {
    container.to = t.to;
    stack.pop();
    attach(container);
  };
  for (;;) {
    const t = tokens[k];
    const top = stack[stack.length - 1];
    const c = punctAt(text, t);
    if (!top) {
      if (root !== undefined) return t ? fail(t, "nothing after the value") : { value: root, error: null };
    } else if (top.kind === "object" && top.expect !== "value") {
      if (top.expect === "comma") {
        if (c === ",") { top.expect = "key"; top.comma = t; k++; continue; }
        if (c === "}") { k++; close(top, t); continue; }
        return fail(t, "expected ',' or '}'");
      }
      if (top.expect === "colon") {
        if (c === ":") { top.expect = "value"; k++; continue; }
        return fail(t, "expected ':'");
      }
      if (c === "}") {
        if (top.expect === "key") return fail(top.comma, "trailing comma");
        k++;
        close(top, t);
        continue;
      }
      if (!t || !isStringToken(t)) return fail(t, top.expect === "first" ? "expected a key or '}'" : "expected a key");
      const key = stringValue(text, t);
      if (key === undefined) return fail(t, isClosed(text, t) ? "invalid string" : "unterminated string");
      top.key = key;
      top.keyFrom = t.from;
      top.keyTo = t.to;
      top.expect = "colon";
      k++;
      continue;
    } else if (top.kind === "array" && top.expect === "comma") {
      if (c === ",") { top.expect = "value"; top.comma = t; k++; continue; }
      if (c === "]") { k++; close(top, t); continue; }
      return fail(t, "expected ',' or ']'");
    } else if (top.kind === "array" && c === "]") {
      if (top.expect === "value") return fail(top.comma, "trailing comma");
      k++;
      close(top, t);
      continue;
    }
    // a value is expected here
    if (!t) return fail(t, "expected a value");
    if (c === "{") {
      stack.push({ kind: "object", from: t.from, to: end, members: [], expect: "first" });
    } else if (c === "[") {
      stack.push({ kind: "array", from: t.from, to: end, items: [], expect: "first" });
    } else if (isStringToken(t)) {
      const value = stringValue(text, t);
      if (value === undefined) return fail(t, isClosed(text, t) ? "invalid string" : "unterminated string");
      attach({ kind: "string", from: t.from, to: t.to, value });
    } else if (t.kind === "number") {
      attach({ kind: "number", from: t.from, to: t.to, value: Number(text.slice(t.from, t.to)) });
    } else if (t.kind === "literal") {
      attach({ kind: "literal", from: t.from, to: t.to, value: LITERALS.get(text.slice(t.from, t.to)) });
    } else {
      return fail(t, t.kind === "invalid" ? "unexpected token" : "expected a value");
    }
    k++;
  }
}
// ------------------------------------------------------------------------------------------------ schema

/** The JSON Schema types a value can have: a type the editor does not know is not checked. */
const TYPES = new Set(["object", "array", "string", "number", "integer", "boolean", "null"]);
/** The keywords whose subschemas are never checked: a value under them is accepted as it is. */
const UNCHECKED = ["anyOf", "oneOf", "allOf", "not", "patternProperties"];
/** How many $ref one resolution follows before it gives up: a cycle of references ends there. */
const MAX_REFS = 32;
/** An ISO date, and a time of day with or without seconds and offset, as the formats below read them. */
const DATE = "\\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\\d|3[01])";
const TIME = "([01]\\d|2[0-3]):[0-5]\\d(:[0-5]\\d(\\.\\d+)?)?([Zz]|[+-]([01]\\d|2[0-3]):[0-5]\\d)?";
/** What a string of each format looks like: a warning, never a refusal, since the server stays the judge. */
const FORMAT_PATTERNS = new Map([
  ["date", new RegExp("^" + DATE + "$")],
  ["time", new RegExp("^" + TIME + "$")],
  ["date-time", new RegExp("^" + DATE + "[Tt]" + TIME + "$")],
  ["uuid", /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/],
]);

/**
 * {@code schema} with its local $ref followed, or null when it is no object, its $ref is not a local one (it is then
 * not checked), or a chain of references runs past MAX_REFS, as a cycle does. {@code root} is what "#" names.
 */
function resolve(schema, root) {
  let s = schema;
  for (let refs = 0; isObject(s) && Object.hasOwn(s, "$ref"); refs++) {
    if (refs === MAX_REFS || typeof s.$ref !== "string") return null;
    s = pointer(root, s.$ref);
  }
  return isObject(s) ? s : null;
}

/** The schema a local $ref names under #/$defs/ or #/definitions/, or undefined for any other reference. */
function pointer(root, ref) {
  if (!ref.startsWith("#/$defs/") && !ref.startsWith("#/definitions/")) return undefined;
  let s = root;
  for (const part of ref.slice(2).split("/")) {
    const name = part.replaceAll("~1", "/").replaceAll("~0", "~");
    if (!isObject(s) || !Object.hasOwn(s, name)) return undefined;
    s = s[name];
  }
  return s;
}

/** The schema of member {@code key} of an object of schema {@code s}, unresolved; null when it has none. */
function memberSchema(s, key) {
  if (isObject(s.properties) && Object.hasOwn(s.properties, key)) return s.properties[key];
  return isObject(s.additionalProperties) ? s.additionalProperties : null;
}

/** The schema of item {@code i} of an array of schema {@code s}, unresolved; null when it has none. */
function itemSchema(s, i) {
  if (Array.isArray(s.items)) return i < s.items.length ? s.items[i] : null;
  return isObject(s.items) ? s.items : null;
}

/** The types {@code s} allows that the editor knows, or null when it says none it knows. */
function typesOf(s) {
  const named = typeof s.type === "string" ? [s.type] : Array.isArray(s.type) ? s.type : [];
  const known = named.filter((type) => typeof type === "string" && TYPES.has(type));
  return known.length ? known : null;
}

/** Whether the parsed {@code node} is of JSON Schema type {@code type}; integer refuses 1.5, not 1.0. */
function hasType(node, type) {
  switch (type) {
    case "object":
    case "array":
    case "string":
    case "number":
      return node.kind === type;
    case "integer":
      return node.kind === "number" && Number.isInteger(node.value);
    case "boolean":
      return node.kind === "literal" && typeof node.value === "boolean";
    default:
      return node.kind === "literal" && node.value === null;
  }
}

/** Whether the parsed {@code node} equals the JSON value {@code v}. */
function same(node, v) {
  switch (node.kind) {
    case "object":
      return isObject(v) && Object.keys(v).length === new Set(node.members.map((m) => m.key)).size
        && node.members.every((m) => Object.hasOwn(v, m.key) && same(m.value, v[m.key]));
    case "array":
      return Array.isArray(v) && v.length === node.items.length && node.items.every((item, i) => same(item, v[i]));
    default:
      return node.value === v;
  }
}

/** The values of an enum as a message lists them: the first five, as JSON. */
const listed = (values) => values.slice(0, 5).map((v) => JSON.stringify(v)).join(", ")
  + (values.length > 5 ? ", …" : "");

/**
 * The schema checks of the parsed {@code value} against {@code schema}, at every depth, in the order of the text. A
 * value of the wrong type is checked no further. An object or an array is marked on its opening bracket, so that a
 * tooltip does not cover all it holds. Its own stack, as the parser.
 */
function check(value, schema) {
  const out = [];
  const diagnostic = (from, to, severity, message) => out.push({ from, to, severity, message });
  const work = [[value, resolve(schema, schema)]];
  while (work.length) {
    const [node, s] = work.pop();
    if (s === null) continue;
    const container = node.kind === "object" || node.kind === "array";
    const from = node.from;
    const to = container ? node.from + 1 : node.to;
    const types = typesOf(s);
    if (types && !types.some((type) => hasType(node, type))) {
      diagnostic(from, to, "error", "expected " + types.join(" or "));
      continue;
    }
    if (Array.isArray(s.enum) && s.enum.length && !s.enum.some((v) => same(node, v))) {
      diagnostic(from, to, "error", "not one of " + listed(s.enum));
      continue;
    }
    if (node.kind === "string") {
      if (typeof s.maxLength === "number" && [...node.value].length > s.maxLength) {
        diagnostic(from, to, "error", "longer than " + s.maxLength + " characters");
      }
      const format = typeof s.format === "string" ? FORMAT_PATTERNS.get(s.format) : undefined;
      if (format && !format.test(node.value)) {
        diagnostic(from, to, "warning", "not a " + s.format + ", such as " + FORMAT_EXAMPLES.get(s.format));
      }
    } else if (node.kind === "object") {
      const keys = new Set(node.members.map((m) => m.key));
      for (const name of Array.isArray(s.required) ? s.required : []) {
        if (typeof name === "string" && !keys.has(name)) {
          diagnostic(from, to, "error", "missing required key " + JSON.stringify(name));
        }
      }
      const properties = isObject(s.properties) ? s.properties : null;
      const closed = properties !== null && Object.keys(properties).length > 0 && s.additionalProperties !== true
        && !isObject(s.additionalProperties) && !UNCHECKED.some((keyword) => Object.hasOwn(s, keyword));
      for (const m of node.members) {
        if (closed && !Object.hasOwn(properties, m.key)) {
          diagnostic(m.keyFrom, m.keyTo, "warning", "unknown key " + JSON.stringify(m.key));
        }
        work.push([m.value, resolve(memberSchema(s, m.key), schema)]);
      }
    } else if (node.kind === "array") {
      node.items.forEach((item, i) => work.push([item, resolve(itemSchema(s, i), schema)]));
    }
  }
  return out.sort((a, b) => a.from - b.from || a.to - b.to);
}
// ------------------------------------------------------------------------------------------------ completion

/**
 * Where {@code caret} is (spec §3.3), from the tokens before it: { position: "key" | "value" | null, schema, keys,
 * current }. schema is the resolved schema of the object whose key is typed, or of the value typed; keys, the keys
 * that object already has, before and after the caret, the one being typed excepted; current, the token the caret
 * is in, being typed, or null. Unlike the parser, it goes on past an error: a text being typed rarely parses.
 */
function contextAt(text, tokens, caret, data) {
  const stack = [];
  let rootDone = false;
  let found = null;
  const valueSchema = (top) => top === undefined ? resolve(data, data)
    : top.schema === null ? null
    : resolve(top.kind === "object" ? memberSchema(top.schema, top.key) : itemSchema(top.schema, top.count), data);
  const here = () => {
    const top = stack[stack.length - 1];
    if (!top) return { frame: null, position: rootDone ? null : "value", schema: resolve(data, data) };
    if (top.kind === "object" && (top.expect === "first" || top.expect === "key")) {
      return { frame: top, position: "key", schema: top.schema };
    }
    if ((top.kind === "object" && top.expect === "value") || (top.kind === "array" && top.expect !== "comma")) {
      return { frame: top, position: "value", schema: valueSchema(top) };
    }
    return { frame: top, position: null, schema: null };
  };
  const step = (t) => {
    const top = stack[stack.length - 1];
    const c = punctAt(text, t);
    if (c === "{" || c === "[") {
      const schema = valueSchema(top);
      if (top) {
        top.count++;
        top.expect = "comma";
      }
      stack.push({ kind: c === "{" ? "object" : "array", schema, keys: new Set(), expect: "first", key: null,
        count: 0 });
    } else if (c === "}" || c === "]") {
      const kind = c === "}" ? "object" : "array";
      for (let i = stack.length - 1; i >= 0; i--) {
        if (stack[i].kind === kind) {
          stack.length = i;
          if (i === 0) rootDone = true;
          break;
        }
      }
    } else if (!top) {
      rootDone = true;
    } else if (c === ",") {
      top.expect = top.kind === "object" ? "key" : "value";
    } else if (c === ":") {
      if (top.kind === "object") top.expect = "value";
    } else if (top.kind === "object" && top.expect !== "colon" && top.expect !== "value" && isStringToken(t)) {
      const key = stringValue(text, t);
      top.key = key !== undefined ? key : text.slice(t.from + 1, t.to);
      top.keys.add(top.key);
      top.expect = "colon";
    } else if (top.kind === "array" || top.expect === "value" || top.expect === "colon") {
      top.count++;
      top.expect = "comma";
    }
  };
  let current = null;
  for (const t of tokens) {
    if (found === null && (t.from >= caret || touches(text, t, caret))) {
      found = here();
      if (t.from < caret) current = t;
    }
    if (found !== null && found.frame !== null && !stack.includes(found.frame)) break;
    if (found !== null && found.frame === null) break;
    if (t === current && found.position === "key") continue;
    step(t);
  }
  if (found === null) found = here();
  return { position: found.position, schema: found.schema,
    keys: found.frame !== null ? found.frame.keys : new Set(), current, inContainer: found.frame !== null };
}

/** Whether the caret is in token {@code t}, typing it: inside a closed string, at the end of an open one or a word. */
const touches = (text, t, caret) => t.kind !== "punct" && t.from < caret
  && (caret < t.to || (caret === t.to && (!isStringToken(t) || !isClosed(text, t))));

/** What a completion says of a schema's type: string, integer, enum, object, string | null …, or any. */
function kindOf(p) {
  if (p === null) return "any";
  if (Array.isArray(p.enum) && p.enum.length) return "enum";
  const types = typesOf(p);
  return types ? types.join(" | ") : isObject(p.properties) ? "object" : "any";
}

/** The types a value of schema {@code p} may take, an object assumed when it lists properties and no type. */
const typesFor = (p) => typesOf(p) || (isObject(p.properties) ? ["object"] : []);

/**
 * The start of a value of schema {@code p}: { text, caret }, caret an offset into text, or undefined for after it.
 * "" with the caret inside, 0, false, null, the first enum value, [] or {} with the caret inside; at the first
 * level, an object whose schema has required keys starts with them.
 */
function valueStart(p, root, depth) {
  if (p === null) return { text: "null" };
  if (Array.isArray(p.enum) && p.enum.length) return { text: JSON.stringify(p.enum[0]) };
  const types = typesFor(p);
  switch (types.find((type) => type !== "null") || types[0]) {
    case "string":
      return { text: "\"\"", caret: 1 };
    case "number":
    case "integer":
      return { text: "0" };
    case "boolean":
      return { text: "false" };
    case "array":
      return { text: "[]", caret: 1 };
    case "object":
      return depth === 0 ? objectStart(p, root) : { text: "{}", caret: 1 };
    default:
      return { text: "null" };
  }
}

/** An object of schema {@code s} with its required keys, the caret in or after the first one's value; else {}. */
function objectStart(s, root) {
  const required = Array.isArray(s.required) ? s.required.filter((name) => typeof name === "string") : [];
  if (!required.length) return { text: "{}", caret: 1 };
  const properties = isObject(s.properties) ? s.properties : {};
  let text = "{";
  let caret;
  for (const name of required) {
    if (text.length > 1) text += ", ";
    text += JSON.stringify(name) + ": ";
    const start = valueStart(resolve(Object.hasOwn(properties, name) ? properties[name] : null, root), root, 1);
    if (caret === undefined) caret = text.length + (start.caret !== undefined ? start.caret : start.text.length);
    text += start.text;
  }
  return { text: text + "}", caret };
}

/**
 * The keys of object schema {@code s} not in {@code present}: required first, then the others, then the read-only
 * ones, each group in schema order. {@code keyOnly}: the key is already followed by ":", only it is replaced.
 */
function keyItems(s, present, keyOnly, root) {
  const properties = isObject(s.properties) ? s.properties : {};
  const required = new Set(Array.isArray(s.required) ? s.required.filter((name) => typeof name === "string") : []);
  const names = [...Object.keys(properties), ...[...required].filter((name) => !Object.hasOwn(properties, name))];
  const ranked = [];
  for (const name of names) {
    if (present.has(name)) continue;
    const p = resolve(Object.hasOwn(properties, name) ? properties[name] : null, root);
    const readOnly = p !== null && p.readOnly === true;
    const mandatory = required.has(name) && !readOnly;
    const description = p !== null && typeof p.description === "string" && p.description ? " — " + p.description : "";
    const key = JSON.stringify(name);
    const item = { insert: key, label: name, kind: "key",
      detail: [kindOf(p), ...(mandatory ? ["required"] : []), ...(readOnly ? ["generated"] : [])].join(", ")
        + description };
    if (!keyOnly) {
      const start = valueStart(p, root, 0);
      item.insert = key + ": " + start.text;
      if (start.caret !== undefined) item.caret = key.length + 2 + start.caret;
    }
    ranked.push({ rank: readOnly ? 2 : mandatory ? 0 : 1, item });
  }
  return ranked.sort((a, b) => a.rank - b.rank).map((r) => r.item);
}

/** The values a value of schema {@code p} may start with: its enum, true and false, null, then {} or []. */
function valueItems(p, root) {
  const items = [];
  const add = (insert, detail, caret) => {
    if (items.some((item) => item.insert === insert)) return;
    items.push(caret === undefined ? { insert, label: insert, detail, kind: "value" }
      : { insert, label: insert, detail, kind: "value", caret });
  };
  if (Array.isArray(p.enum)) for (const v of p.enum) add(JSON.stringify(v), "enum");
  const types = typesFor(p);
  if (types.includes("boolean")) {
    add("true", "boolean");
    add("false", "boolean");
  }
  if (types.includes("null")) add("null", "null");
  if (types.includes("object")) {
    const start = objectStart(p, root);
    add(start.text, "object", start.caret);
  }
  if (types.includes("array")) add("[]", "array", 1);
  return items;
}

/**
 * The completion at {@code caret} (spec §3.3): { from, to, items }, from-to what is already typed, a key with its
 * quotes (a string with no closing quote up to the caret only, since it runs to the end of its line; so too a string
 * whose closing quote is another member's opening one, a punctuation character between the caret and it), items
 * filtered by it ignoring case; null anywhere else, with no schema for the place, or with no item left. Inside an
 * object or an array, an item followed by another member ends with "," (the caret staying before it), so that
 * accepting it keeps the text JSON.
 */
function complete(text, caret, data) {
  const at = contextAt(text, lex(text), caret, data);
  if (at.position === null || at.schema === null) return null;
  const t = at.current;
  const from = t ? t.from : caret;
  const swallowed = t !== null && t.kind === "string" && isClosed(text, t)
    && /[,:{}[\]]/.test(text.slice(caret, t.to - 1));
  const to = t && !swallowed && (!isStringToken(t) || isClosed(text, t)) ? t.to : caret;
  let items;
  if (at.position === "key") {
    const prefix = t ? text.slice(t.from + (isStringToken(t) ? 1 : 0), caret).toLowerCase() : "";
    items = keyItems(at.schema, at.keys, t !== null && t.kind === "key", data)
      .filter((item) => item.label.toLowerCase().startsWith(prefix));
  } else {
    const prefix = t ? text.slice(t.from, caret).toLowerCase() : "";
    items = valueItems(at.schema, data).filter((item) => item.insert.toLowerCase().startsWith(prefix));
  }
  if (!items.length) return null;
  if (at.inContainer && memberFollows(text, to)) {
    for (const item of items) {
      if (item.caret === undefined) item.caret = item.insert.length;
      item.insert += ",";
    }
  }
  return { from, to, items };
}

/** Whether a member follows offset {@code i}: the next character that is not blank is none of , : } ] (nor the end). */
function memberFollows(text, i) {
  while (i < text.length && isBlank(text[i])) i++;
  return i < text.length && !",:}]".includes(text[i]);
}
// ------------------------------------------------------------------------------------------------ formatting

/** The line of {@code offset}, counted from 1. */
function lineOf(text, offset) {
  let line = 1;
  for (let i = text.indexOf("\n"); i >= 0 && i < offset; i = text.indexOf("\n", i + 1)) line++;
  return line;
}

/**
 * {@code text} re-indented from its tokens: two spaces, one member per line, an empty {} or [] kept on one line, the
 * text of every string and number copied as written. Throws, saying why, when the text does not parse.
 */
function format(text) {
  const tokens = lex(text);
  const { error } = parse(text, tokens);
  if (error) throw new Error("line " + lineOf(text, error.from) + ": " + error.message);
  let out = "";
  let depth = 0;
  for (let k = 0; k < tokens.length; k++) {
    const t = tokens[k];
    const c = punctAt(text, t);
    if (c === "{" || c === "[") {
      if (punctAt(text, tokens[k + 1]) === (c === "{" ? "}" : "]")) {
        out += c === "{" ? "{}" : "[]";
        k++;
      } else {
        depth++;
        out += c + "\n" + INDENT.repeat(depth);
      }
    } else if (c === "}" || c === "]") {
      depth--;
      out += "\n" + INDENT.repeat(depth) + c;
    } else if (c === ",") {
      out += ",\n" + INDENT.repeat(depth);
    } else if (c === ":") {
      out += ": ";
    } else {
      out += text.slice(t.from, t.to);
    }
  }
  return out;
}
// ------------------------------------------------------------------------------------------------ the language

/** JSON, its data the JSON Schema of the value (spec §3). */
export const jsonLanguage = Object.freeze({
  id: "json",
  tokenize: (text) => lex(text),
  diagnose(text, data) {
    const { value, error } = parse(text, lex(text));
    return error ? [error] : check(value, data);
  },
  complete,
  format,
  pairs: Object.freeze(["{}", "[]", "()", "\"\""]),
});

// ------------------------------------------------------------------------------------------------ keystrokes

/** The offset where the line holding {@code offset} starts. */
const lineStart = (text, offset) => offset === 0 ? 0 : text.lastIndexOf("\n", offset - 1) + 1;

/** The lines {@code start}-{@code end} touch, from the start of the first to the end of the last. */
function lineSpan(text, start, end) {
  const last = end > start && text[end - 1] === "\n" ? end - 1 : end;
  const to = text.indexOf("\n", last);
  return { from: lineStart(text, start), to: to < 0 ? text.length : to };
}

/** The string token {@code offset} is inside of, its closing quote excluded, or null. */
function stringAround(language, text, offset, data) {
  for (const t of language.tokenize(text, data)) {
    if (t.from >= offset) return null;
    if (isStringToken(t) && (offset < t.to || (offset === t.to && !isClosed(text, t)))) return t;
  }
  return null;
}

/**
 * Whether a key pressed with these modifiers is a command for the browser rather than something typed: Command held,
 * or Control without Alt. A character typed with Option (a French Mac keyboard types { and [ so) or with AltGr (which
 * Windows reports as Control and Alt) is typed, and gets the smart keystrokes; a key that types no character, such as
 * Option+Backspace, stays the browser's.
 */
export function isShortcut(key, ctrlKey, altKey, metaKey) {
  if (metaKey || (ctrlKey && !altKey)) return true;
  return (ctrlKey || altKey) && String(key).length !== 1;
}

/**
 * The pairs of {@code language} with {@code data}: a query's own, which its dialect's quotes make (SQL spec §3), or
 * its fixed pairs.
 */
export function pairsOf(language, data) {
  if (typeof language.pairsOf === "function") return language.pairsOf(data);
  return Array.isArray(language.pairs) ? language.pairs : [];
}

/**
 * The edit {@code key} makes in {@code text}, whose selection is {@code selectionStart}-{@code selectionEnd} (spec
 * §3.5): { from, to, insert, caret }, caret an offset into insert as on a completion item, and anchor, when present,
 * the other end of the selection it leaves, an offset into insert too; an empty insert over an empty range only moves
 * the caret. null: the browser types the key itself. The keys: an opening or closing character of the language's
 * pairs with {@code data} (pairsOf), "Enter", "Backspace", "Tab", "Shift+Tab".
 */
export function keystroke(language, text, selectionStart, selectionEnd, key, data) {
  const start = Math.min(selectionStart, selectionEnd);
  const end = Math.max(selectionStart, selectionEnd);
  if (key === "Enter") return enter(text, start, end);
  if (key === "Tab") {
    return start === end ? { from: start, to: start, insert: INDENT, caret: INDENT.length } : indent(text, start, end);
  }
  if (key === "Shift+Tab") return outdent(text, start, end);
  const pairs = pairsOf(language, data);
  if (key === "Backspace") return start === end ? backspace(language, pairs, text, start, data) : null;
  const opening = pairs.find((pair) => pair[0] === key);
  const closing = pairs.find((pair) => pair[1] === key);
  if (!opening && !closing) return null;
  // a quote opens and closes its strings: " in JSON, ' in a query, and " around a SQL query's quoted name
  const quote = pairs.some((pair) => pair[0] === key && pair[1] === key);
  if (start !== end) {
    return opening ? { from: start, to: end, insert: key + text.slice(start, end) + opening[1], anchor: 1,
      caret: 1 + end - start } : null;
  }
  const string = stringAround(language, text, start, data);
  if (closing && text[start] === key
      && (quote ? string !== null && string.to === start + 1 && isClosed(text, string) : string === null)) {
    return { from: start + 1, to: start + 1, insert: "", caret: 0 };
  }
  if (!opening || string !== null) return null;
  if (quote && /[\p{L}\p{N}]$/u.test(text.slice(Math.max(0, start - 2), start))) return null;
  return { from: start, to: start, insert: opening, caret: 1 };
}

/** Enter: the line's indentation kept; between {} or [], an indented line and the closing character on the next. */
function enter(text, start, end) {
  const indentation = /^[ \t]*/.exec(text.slice(lineStart(text, start), start))[0];
  const before = text[start - 1];
  const after = text[end];
  if ((before === "{" && after === "}") || (before === "[" && after === "]")) {
    const opened = "\n" + indentation + INDENT;
    return { from: start, to: end, insert: opened + "\n" + indentation, caret: opened.length };
  }
  return { from: start, to: end, insert: "\n" + indentation, caret: 1 + indentation.length };
}

/** Backspace right between an empty pair of the language, an empty string's quotes included, deletes both. */
function backspace(language, pairs, text, offset, data) {
  if (offset === 0 || !pairs.includes(text.slice(offset - 1, offset + 1))) return null;
  if (text[offset] === text[offset - 1]) {
    const empty = language.tokenize(text, data).find((t) => t.from === offset - 1);
    if (!empty || !isStringToken(empty) || empty.to !== offset + 1) return null;
  }
  return { from: offset - 1, to: offset + 1, insert: "", caret: 0 };
}

/** Tab over a selection: every line it touches indented, and selected. */
function indent(text, start, end) {
  const { from, to } = lineSpan(text, start, end);
  const insert = text.slice(from, to).split("\n").map((line) => INDENT + line).join("\n");
  return { from, to, insert, anchor: 0, caret: insert.length };
}

/** Shift+Tab: every line the selection or the caret touches outdented by one level; null when none can be. */
function outdent(text, start, end) {
  const { from, to } = lineSpan(text, start, end);
  const lines = text.slice(from, to).split("\n");
  const cuts = lines.map((line) => line.startsWith(INDENT) ? INDENT.length : /^[ \t]/.test(line) ? 1 : 0);
  if (cuts.every((cut) => cut === 0)) return null;
  const insert = lines.map((line, i) => line.slice(cuts[i])).join("\n");
  if (start === end) return { from, to, insert, caret: Math.max(0, start - from - cuts[0]) };
  return { from, to, insert, anchor: 0, caret: insert.length };
}

// ------------------------------------------------------------------------------------------------ query: tokens

/** The dialect of data that says none, or of each word it leaves out: JDQL's, as Mansart reads it (spec §2.2). */
const DIALECT = Object.freeze({
  keywords: ["SELECT", "FROM", "WHERE", "ORDER", "BY", "AND", "OR", "NOT", "IS", "NULL", "BETWEEN", "LIKE", "IN",
    "ASC", "DESC", "UPDATE", "SET", "DELETE", "COUNT", "THIS", "SUM", "AVG", "MIN", "MAX", "TRUE", "FALSE"],
  functions: ["UPPER", "LOWER", "LENGTH", "ABS", "CONCAT", "COUNT", "SUM", "AVG", "MIN", "MAX"],
  clauses: ["SELECT", "FROM", "WHERE", "ORDER BY", "SET", "UPDATE", "DELETE FROM"],
  targetAfter: ["FROM", "UPDATE"],
  self: "this",
  quote: "'",
});
/** The operators of a query, the longest first, so that <= is not read as < then =. */
const OPERATORS = ["<=", ">=", "<>", "!=", "=", "<", ">", "+", "-", "*", "/"];
/** SQL's, its concatenation and its modulo included; a cast, ::, is read before a parameter is. */
const SQL_OPERATORS = ["||", ...OPERATORS, "%"];
/** What starts a name and what continues it, as JDQL reads them: a letter or _, then digits too. */
const NAME_START = /[\p{L}_]/u;
const NAME_PART = /[\p{L}\p{N}_]/u;
/** The words that join two queries: each branch has its own targets. */
const SET_OPERATORS = new Set(["UNION", "INTERSECT", "EXCEPT"]);
const isDigit = (c) => c !== undefined && c >= "0" && c <= "9";
/** The vocabularies read so far, by the data they were read from: a large one is read once, not on every key. */
const VOCABULARIES = new WeakMap();

/** The words of a dialect's list, in capitals, or {@code fallback}'s when it is no list. */
const wordsOf = (list, fallback) => (Array.isArray(list) ? list : fallback)
  .filter((w) => typeof w === "string" && w.trim() !== "").map((w) => w.trim().toUpperCase());

/**
 * The vocabulary of a query language's data (spec §2.2), read once per data object: keywords and functions (Sets of
 * capitals, and keywordList and functionList in the dialect's order), clauses (each a list of words, the longest
 * first), targetAfter (a Set), self (null when the dialect says null), quote, and targets, a Map of each target's name
 * to { name, detail, schema, attributes }, attributes a Map of each name to { name, type, format, enum, detail,
 * target }. SQL's options (SQL spec §3): aliases, identifierQuote (null for none) and unquotedCase ("lower", "upper"
 * or null), how the database stores a name written without quotes, and reserved (a Set of capitals, null when the
 * dialect lists none): the words a name needs quotes for, where the keywords are all that colouring reads. Anything odd is left out; data that is no object
 * reads as the default dialect and no target.
 */
function vocabulary(data) {
  if (!isObject(data)) return NO_VOCABULARY;
  let known = VOCABULARIES.get(data);
  if (known === undefined) {
    known = readVocabulary(data);
    VOCABULARIES.set(data, known);
  }
  return known;
}

/** Whether {@code q} may delimit a string or a name: one character that is no blank, no name, no punctuation. */
const isQuote = (q) => typeof q === "string" && q.length === 1 && !isBlank(q) && !NAME_PART.test(q)
  && !"(),.:?!".includes(q) && !OPERATORS.includes(q);

function readVocabulary(data) {
  const d = isObject(data.dialect) ? data.dialect : {};
  const keywords = wordsOf(d.keywords, DIALECT.keywords);
  const functions = wordsOf(d.functions, DIALECT.functions);
  const quote = isQuote(d.quote) ? d.quote : DIALECT.quote;
  const self = d.self === null ? null
    : typeof d.self === "string" && /^[\p{L}_][\p{L}\p{N}_]*$/u.test(d.self) ? d.self : DIALECT.self;
  const targets = new Map();
  for (const [name, t] of Object.entries(isObject(data.targets) ? data.targets : {})) {
    if (!isObject(t)) continue;
    const attributes = new Map();
    for (const [attribute, a] of Object.entries(isObject(t.attributes) ? t.attributes : {})) {
      if (!isObject(a)) continue;
      attributes.set(attribute, { name: attribute, type: typeof a.type === "string" ? a.type : null,
        format: typeof a.format === "string" ? a.format : null, enum: Array.isArray(a.enum) ? a.enum : null,
        detail: typeof a.detail === "string" ? a.detail : "", target: typeof a.target === "string" ? a.target : null });
    }
    targets.set(name, { name, detail: typeof t.detail === "string" ? t.detail : "",
      schema: typeof t.schema === "string" ? t.schema : null, attributes });
  }
  return { keywords: new Set(keywords), keywordList: keywords, functions: new Set(functions), functionList: functions,
    clauses: wordsOf(d.clauses, DIALECT.clauses).map((c) => c.split(/\s+/)).sort((a, b) => b.length - a.length),
    targetAfter: new Set(wordsOf(d.targetAfter, DIALECT.targetAfter)), self, quote, targets,
    reserved: Array.isArray(d.reserved) ? new Set(wordsOf(d.reserved, [])) : null, aliases: d.aliases === true, identifierQuote: isQuote(d.identifierQuote) && d.identifierQuote !== quote
      ? d.identifierQuote : null, unquotedCase: d.unquotedCase === "lower" || d.unquotedCase === "upper"
      ? d.unquotedCase : null };
}

/** The vocabulary of no data: the default dialect, and no target. */
const NO_VOCABULARY = readVocabulary({});

/**
 * The raw tokens of a query read with the vocabulary {@code v}: { tokens, comments }, a token { from, to, kind }, kind
 * name, string, number, parameter (:name, ?1), operator, punct (( ) , .) or invalid (one character). A string runs
 * from the dialect's quote to the next one that is not doubled, or to the end of its line when there is none; so does
 * a quoted name, between two identifierQuote, a name marked quoted. A number written into a name, 12ab, is invalid as
 * a whole. In SQL (a dialect with aliases) a -- or /* comment is no token: comments holds it, { from, to, kind:
 * "comment", open }, open when a /* is never closed; ::, || and % are operators.
 */
function lexQuery(text, v) {
  const tokens = [];
  const comments = [];
  const sql = v.aliases;
  const n = text.length;
  let i = 0;
  while (i < n) {
    const c = text[i];
    if (isBlank(c)) {
      i++;
      continue;
    }
    let j = i + 1;
    let kind;
    if (sql && ((c === "-" && text[j] === "-") || (c === "/" && text[j] === "*"))) {
      const end = c === "/" ? text.indexOf("*/", j + 1) : -1;
      if (c === "/") j = end < 0 ? n : end + 2;
      else while (j < n && text[j] !== "\n" && text[j] !== "\r") j++;
      comments.push({ from: i, to: j, kind: "comment", open: c === "/" && end < 0 });
      i = j;
      continue;
    }
    if (c === v.quote || c === v.identifierQuote) {
      kind = c === v.quote ? "string" : "name";
      while (j < n && text[j] !== "\n" && text[j] !== "\r") {
        if (text[j] === c && text[j + 1] === c) {
          j += 2;
        } else if (text[j++] === c) {
          break;
        }
      }
    } else if (isDigit(c)) {
      kind = "number";
      while (isDigit(text[j])) j++;
      if (text[j] === "." && isDigit(text[j + 1])) for (j += 1; isDigit(text[j]); j++);
      if (j < n && "lLfFdD".includes(text[j])) j++;
      if (j < n && NAME_PART.test(text[j])) {
        while (j < n && NAME_PART.test(text[j])) j++;
        kind = "invalid";
      }
    } else if (NAME_START.test(c)) {
      kind = "name";
      while (j < n && NAME_PART.test(text[j])) j++;
    } else if (sql && c === ":" && text[j] === ":") {
      kind = "operator";
      j = i + 2;
    } else if ((c === ":" && j < n && NAME_START.test(text[j])) || (c === "?" && isDigit(text[j]))) {
      kind = "parameter";
      while (j < n && (c === ":" ? NAME_PART.test(text[j]) : isDigit(text[j]))) j++;
    } else if ("(),.".includes(c)) {
      kind = "punct";
    } else {
      const operator = (sql ? SQL_OPERATORS : OPERATORS).find((o) => text.startsWith(o, i));
      kind = operator ? "operator" : "invalid";
      if (operator) j = i + operator.length;
      else if (c >= "\uD800" && c <= "\uDBFF" && j < n) j++;          // a character outside the BMP stays whole
    }
    tokens.push(c === v.identifierQuote ? { from: i, to: j, kind, quoted: true } : { from: i, to: j, kind });
    i = j;
  }
  return { tokens, comments };
}

/** The last text read and what it gave: one draw asks for the tokens, the diagnostics and the parameters of it. */
let lastRead = { text: null, data: null, read: null };

/**
 * Whether token {@code k} of {@code tokens} is where a value goes: right of a comparison outside a SET, of LIKE, a
 * bound of BETWEEN, an element of an IN (…) list. A name there is a literal (spec §3.4).
 */
function valueTest(text, tokens) {
  const word = (t, w) => t !== undefined && t.kind === "keyword" && t.word === w;
  const punctIs = (t, c) => t !== undefined && t.kind === "punct" && text[t.from] === c;
  const inSet = (k) => {
    for (let i = k - 1; i >= 0; i--) {
      if (word(tokens[i], "SET") || word(tokens[i], "WHERE")) return word(tokens[i], "SET");
    }
    return false;
  };
  // The left operand of a comparison is a parameter or a literal (:min < price): the right one is the attribute.
  const valueOnTheLeft = (t) => t !== undefined
    && (t.kind === "parameter" || t.kind === "string" || t.kind === "number");
  const inList = (k) => {
    let depth = 0;
    for (let i = k - 1; i >= 0; i--) {
      if (punctIs(tokens[i], ")")) depth++;
      else if (punctIs(tokens[i], "(") && depth-- === 0) return word(tokens[i - 1], "IN");
    }
    return false;
  };
  return (k) => {
    const before = tokens[k - 1];
    if (before === undefined) return false;
    if (before.kind === "operator") {
      return COMPARISONS.has(text.slice(before.from, before.to)) && !valueOnTheLeft(tokens[k - 2]) && !inSet(k);
    }
    if (word(before, "LIKE") || word(before, "BETWEEN")) return true;
    if (word(before, "AND") && word(tokens[k - 3], "BETWEEN")) return true;
    return (punctIs(before, "(") || punctIs(before, ",")) && inList(k);
  };
}

/**
 * {@code text} read with the vocabulary of {@code data} (spec §3.1-§3.2): { v, tokens, comments, target, scope }. A
 * token is { from, to, kind }, kind keyword, function, target, attribute, identifier, string, number, parameter,
 * operator, punct or invalid; a word also has word, its capitals; a name of a path pathFrom, where the path starts,
 * and attribute when it resolves to one, or self when it is the dialect's self; a name that is wrong, problem, what is
 * wrong. target is the target named right after the first targetAfter word, wherever the caret is, or null when that
 * name is unknown, qualified (a.b.C, never checked) or missing. A path goes through the targets one step at a time: a
 * cycle of references costs one lookup per step of the text. comments are SQL's (lexQuery); SQL reads its targets and
 * paths with readSql, which gives scope, every target of the statement; JDQL's scope is empty.
 */
function read(text, data) {
  if (lastRead.text === text && lastRead.data === data) return lastRead.read;
  const v = vocabulary(data);
  const { tokens, comments } = lexQuery(text, v);
  const self = v.self === null ? null : v.self.toUpperCase();
  const isDot = (t) => t !== undefined && t.kind === "punct" && text[t.from] === ".";
  const joined = (a, b) => a !== undefined && b !== undefined && a.to === b.from;
  // A word next to a dot is a name of a path; else a function before "(", a keyword, or a name. A quoted name is a
  // name, whatever it spells.
  tokens.forEach((t, k) => {
    if (t.kind !== "name" || t.quoted) return;
    t.word = text.slice(t.from, t.to).toUpperCase();
    const next = tokens[k + 1];
    if ((isDot(tokens[k - 1]) && joined(tokens[k - 1], t)) || (isDot(next) && joined(t, next))) return;
    if (next !== undefined && next.kind === "punct" && text[next.from] === "(" && v.functions.has(t.word)) {
      t.kind = "function";
    } else if (v.keywords.has(t.word)) {
      t.kind = "keyword";
      if (t.word === self) t.self = true;
    }
  });
  if (v.aliases) {
    lastRead = { text, data, read: { v, tokens, comments, ...readSql(text, v, tokens) } };
    return lastRead.read;
  }
  // The name right after a targetAfter word is a target, known or not (a known one may be spelt as a keyword, such
  // as Order); the first one is the query's.
  let target = null;
  let first = true;
  tokens.forEach((t, k) => {
    const name = tokens[k + 1];
    if (t.kind !== "keyword" || !v.targetAfter.has(t.word) || name === undefined) return;
    const written = text.slice(name.from, name.to);
    if (name.kind !== "name" && !(name.kind === "keyword" && v.targets.has(written))) return;
    name.kind = "name";
    name.self = false;
    name.position = "target";
    const qualified = isDot(tokens[k + 2]) && joined(name, tokens[k + 2]);
    const entry = qualified ? null : v.targets.get(written) || null;
    if (entry !== null) name.kind = "target";
    else if (!qualified && v.targets.size) name.problem = "unknown target " + written;
    if (first) target = entry;
    first = false;
  });
  // A name where a value goes is a literal, such as an enum constant (pkg.Status.OPEN) or a bare word read as a
  // string.
  const isValue = valueTest(text, tokens);
  // Every other name heads a path, name.name…, resolved from the target one step at a time; with no known target,
  // or after a qualified or unknown one, nothing is checked.
  tokens.forEach((head, k) => {
    if (head.kind !== "name" || (isDot(tokens[k - 1]) && joined(tokens[k - 1], head))) return;
    if (head.position !== "target" && head.word !== self && isValue(k)) {
      for (let at = k; tokens[at] !== undefined && (at === k || tokens[at].kind === "name"); at += 2) {
        tokens[at].kind = "identifier";
        if (!isDot(tokens[at + 1]) || !joined(tokens[at], tokens[at + 1])) break;
      }
      return;
    }
    let entry = head.position === "target" ? null : target;
    for (let at = k; ; at += 2) {
      const t = tokens[at];
      const name = text.slice(t.from, t.to);
      t.pathFrom = head.from;
      if (at === k && head.position !== "target" && t.word === self) {
        t.kind = "keyword";
        t.self = true;
      } else if (entry !== null && entry.attributes.has(name)) {
        t.kind = "attribute";
        t.attribute = entry.attributes.get(name);
      } else {
        t.kind = "identifier";
        if (entry !== null && entry.attributes.size) t.problem = "unknown attribute " + name + " of " + entry.name;
      }
      const dot = tokens[at + 1];
      if (!isDot(dot) || !joined(t, dot)) break;
      const after = tokens[at + 2];
      const more = after !== undefined && after.kind === "name" && joined(dot, after);
      if (t.attribute !== undefined && t.attribute.target === null) {
        (more ? after : dot).problem = name + " is not a reference";
      }
      entry = t.self ? entry : t.attribute !== undefined && t.attribute.target !== null
        ? v.targets.get(t.attribute.target) || null : null;
      if (!more) break;
    }
  });
  lastRead = { text, data, read: { v, tokens, comments, target, scope: [] } };
  return lastRead.read;
}

/** A name written without quotes as the database stores it: in lower case or in capitals when the dialect says so. */
const folded = (v, name) => v.unquotedCase === "lower" ? name.toLowerCase()
  : v.unquotedCase === "upper" ? name.toUpperCase() : name;

/** The name a name token stands for: a quoted one's text between its quotes, a doubled quote read as one. */
function nameOf(text, t, v) {
  if (!t.quoted) return text.slice(t.from, t.to);
  const q = v.identifierQuote;
  return text.slice(t.from + 1, isClosed(text, t) ? t.to - 1 : t.to).replaceAll(q + q, q);
}

/** The key of a name token: a quoted name as written, an unquoted one as the database stores it. */
const keyOf = (text, t, v) => t.quoted ? nameOf(text, t, v) : folded(v, nameOf(text, t, v));

/** Whether two keys name the same thing: equal, or equal ignoring case when the dialect keeps names as written. */
const sameName = (v, a, b) => a === b || (v.unquotedCase === null && a.toLowerCase() === b.toLowerCase());

/**
 * The entry of {@code map}, targets or attributes, that {@code key} names: as it is, then, for an unquoted name when
 * the dialect does not say how it stores names, ignoring case (SQL spec §3); null when none does.
 */
function lookup(v, map, key, quoted) {
  const found = map.get(key);
  if (found !== undefined || quoted || v.unquotedCase !== null) return found || null;
  const lower = key.toLowerCase();
  for (const [name, entry] of map) if (name.toLowerCase() === lower) return entry;
  return null;
}

/** {@code names} as a sentence: "a", "a and b", "a, b and c", with {@code word} for "and". */
const sentence = (names, word) => names.length < 2 ? names.join("")
  : names.slice(0, -1).join(", ") + " " + word + " " + names[names.length - 1];

/** A target of a scope as a message names it: its table, and its alias when it has one, "tasks t". */
const scopeName = (s) => s.written === null ? s.label : s.label + " " + s.written;

/** The target of {@code scope} that {@code key} names: by its alias first, then by its name; null when none does. */
const scoped = (v, scope, key) => scope.find((s) => s.alias !== null && sameName(v, s.alias, key))
  || scope.find((s) => sameName(v, s.name, key)) || null;

/**
 * The targets and the paths of a SQL query (SQL spec §3), its dialect having aliases: { target, scope }, scope one {
 * entry, label, name, alias, written } per target of the statement in the order of the text — its vocabulary entry
 * (null when it has none), its name as a message says it, the key of its name and of its alias (null for none), its
 * alias as written. Only the outer level names targets: a targetAfter word in parentheses (EXTRACT(YEAR FROM d))
 * names none, and what a sub-query holds stays unchecked. FROM takes a list, comma separated; a name after a target,
 * or AS and a name, aliases it, a keyword never; schema.name is looked up as written, then without its schema. A
 * path's head is an alias, a target's name or a column of a target in scope; a bare name is a column of any target in
 * scope; a name where a value goes is a literal, unless it is a path from an alias or a table. A common table
 * expression's name and columns, an alias of the select list, a cast's type (::type), an unknown function and a field
 * before FROM in a call (EXTRACT(EPOCH FROM d)) are not checked. A sub-query or a function's rows after FROM or JOIN,
 * LATERAL or not ((SELECT …) x, generate_series(1, 3) AS g(n)), is a target whose columns are unknown, named by its
 * alias; it is derived: completion never offers it as a table. target is the first target's entry.
 */
function readSql(text, v, tokens) {
  const isDot = (t) => t !== undefined && t.kind === "punct" && text[t.from] === ".";
  const joined = (a, b) => a !== undefined && b !== undefined && a.to === b.from;
  const punctIs = (t, c) => t !== undefined && t.kind === "punct" && text[t.from] === c;
  const word = (t, w) => t !== undefined && t.kind === "keyword" && t.word === w;
  const isName = (t) => t !== undefined && t.kind === "name";
  const key = (t) => keyOf(text, t, v);
  // How deep in parentheses each token is, and whether it is inside a sub-query's.
  const open = [];
  tokens.forEach((t, k) => {
    if (punctIs(t, ")") && open.length) open.pop();
    t.depth = open.length;
    t.sub = open.length > 0 && open[open.length - 1];
    if (punctIs(t, "(")) open.push(t.sub || ["SELECT", "WITH", "VALUES"].some((w) => word(tokens[k + 1], w)));
  });
  // Which branch of a UNION, INTERSECT or EXCEPT each token is in: every branch is a statement with a scope of its own.
  let branch = 0;
  for (const t of tokens) {
    if (t.depth === 0 && (t.kind === "keyword" || t.kind === "name") && !t.quoted && SET_OPERATORS.has(t.word)) branch++;
    t.branch = branch;
  }
  // The index of the token that closes the parenthesis at k, the last token when none does.
  const closing = (k) => {
    for (let j = k + 1; j < tokens.length; j++) if (punctIs(tokens[j], ")") && tokens[j].depth === tokens[k].depth) {
      return j;
    }
    return tokens.length - 1;
  };
  // Names declared in parentheses, such as a CTE's or a derived table's columns: names, never checked.
  const declared = (from, to) => {
    for (let j = from + 1; j < to; j++) if (isName(tokens[j])) {
      tokens[j].kind = "identifier";
      tokens[j].position = "alias";
    }
  };
  // WITH name AS (…) or WITH name (columns) AS (…): a common table expression, a target whose columns are unknown.
  const ctes = [];
  tokens.forEach((t, k) => {
    if (!isName(t) || t.depth !== 0) return;
    const columns = punctIs(tokens[k + 1], "(") ? closing(k + 1) : -1;
    const as = columns < 0 ? k + 1 : columns + 1;
    if (word(tokens[as], "AS") && punctIs(tokens[as + 1], "(")) {
      t.kind = "target";
      t.position = "target";
      ctes.push(key(t));
      if (columns >= 0) declared(k + 1, columns);
    }
  });
  const scope = [];
  tokens.forEach((t, k) => {
    if (t.kind !== "keyword" || !v.targetAfter.has(t.word) || t.depth !== 0) return;
    for (let at = k + 1; ;) {
      const lateral = tokens[at] !== undefined
        && text.slice(tokens[at].from, tokens[at].to).toUpperCase() === "LATERAL";
      if (lateral && (t.word === "FROM" || t.word === "JOIN")) {
        tokens[at].kind = "keyword";
        at++;
      }
      const first = tokens[at];
      // A sub-query or a function's rows after FROM or JOIN: a derived target, its alias its name, its columns unknown.
      const call = isName(first) && punctIs(tokens[at + 1], "(") && joined(first, tokens[at + 1]);
      if ((t.word === "FROM" || t.word === "JOIN") && (punctIs(first, "(") || call)) {
        if (call) {
          first.kind = "identifier";
          first.position = "call";
        }
        let next = closing(call ? at + 1 : at) + 1;
        let alias = null;
        if (word(tokens[next], "AS") && isName(tokens[next + 1])) {
          alias = tokens[next + 1];
          next += 2;
        } else if (isName(tokens[next])) {
          alias = tokens[next];
          next += 1;
        }
        if (alias !== null) {
          alias.kind = "target";
          alias.position = "alias";
          if (punctIs(tokens[next], "(")) {
            const columns = closing(next);
            declared(next, columns);
            next = columns + 1;
          }
        }
        scope.push({ branch: t.branch, entry: null, label: call ? text.slice(first.from, first.to) : "sub-query",
          name: alias !== null ? key(alias) : call ? key(first) : "", alias: alias === null ? null : key(alias),
          written: alias === null ? null : nameOf(text, alias, v), derived: true });
        if (t.word !== "FROM" || !punctIs(tokens[next], ",")) return;
        at = next + 1;
        continue;
      }
      if (!isName(first) && !(first !== undefined && first.kind === "keyword"
        && lookup(v, v.targets, key(first), false) !== null)) return;
      let end = at;
      while (isDot(tokens[end + 1]) && joined(tokens[end], tokens[end + 1]) && isName(tokens[end + 2])
        && joined(tokens[end + 1], tokens[end + 2])) end += 2;
      const keys = [];
      for (let i = at; i <= end; i += 2) keys.push(key(tokens[i]));
      const last = tokens[end];
      let entry = lookup(v, v.targets, keys.join("."), at === end && first.quoted === true);
      if (entry === null && end > at) entry = lookup(v, v.targets, keys[keys.length - 1], last.quoted === true);
      const cte = at === end && ctes.some((c) => sameName(v, c, keys[0]));
      for (let i = at; i <= end; i += 2) {
        tokens[i].kind = entry !== null || cte ? "target" : "identifier";
        tokens[i].position = "target";
      }
      // a qualified name that is not found is never checked, as JDQL's
      if (entry === null && !cte && at === end && v.targets.size) last.problem = "unknown target " + keys[0];
      let next = end + 1;
      let alias = null;
      if (word(tokens[next], "AS") && isName(tokens[next + 1])) {
        alias = tokens[next + 1];
        next += 2;
      } else if (isName(tokens[next])) {
        alias = tokens[next];
        next += 1;
      }
      if (alias !== null) {
        alias.kind = "target";
        alias.position = "alias";
      }
      scope.push({ branch: t.branch, entry, label: entry !== null ? entry.name : text.slice(first.from, last.to),
        name: keys[keys.length - 1], alias: alias === null ? null : key(alias),
        written: alias === null ? null : nameOf(text, alias, v) });
      if (t.word !== "FROM" || !punctIs(tokens[next], ",")) return;
      at = next + 1;
    }
  });
  // An alias of the select list (AS name, or a name right after an expression), a cast's type and an unknown
  // function's name: names, never checked; the select list's aliases may be named again (ORDER BY n).
  const ends = (t) => t !== undefined && (["name", "string", "number", "parameter"].includes(t.kind)
    || punctIs(t, ")") || ["END", "NULL", "TRUE", "FALSE"].some((w) => word(t, w)));
  const outputs = [];
  tokens.forEach((t, k) => {
    const before = tokens[k - 1];
    if (!isName(t) || t.position !== undefined || (isDot(before) && joined(before, t))
      || (isDot(tokens[k + 1]) && joined(t, tokens[k + 1]))) return;
    if (word(before, "AS") || (ends(before) && !t.sub)) {
      t.kind = "identifier";
      t.position = "alias";
      outputs.push(key(t));
    } else if (before !== undefined && before.kind === "operator" && text.slice(before.from, before.to) === "::") {
      t.kind = "identifier";
      t.position = "type";
    } else if (punctIs(tokens[k + 1], "(")) {
      t.kind = "identifier";
      t.position = "call";
    }
  });
  // Every other name heads a path, from an alias or a table of the scope, or from a column of its targets. A bare
  // name that no target has is an error only when every target in scope is known with its columns.
  const isValue = valueTest(text, tokens);
  const knownIn = (inScope) => inScope.length > 0
    && inScope.every((s) => s.entry !== null && s.entry.attributes.size > 0);
  // Whether token k is a column of a USING (…) list, which names it in both tables by definition.
  const usingList = (k) => {
    let depth = 0;
    for (let i = k - 1; i >= 0; i--) {
      if (punctIs(tokens[i], ")")) depth++;
      else if (punctIs(tokens[i], "(") && depth-- === 0) {
        return tokens[i - 1] !== undefined && tokens[i - 1].word === "USING";
      }
    }
    return false;
  };
  tokens.forEach((head, k) => {
    if (!isName(head) || head.position !== undefined || (isDot(tokens[k - 1]) && joined(tokens[k - 1], head))) return;
    const dotted = isDot(tokens[k + 1]) && joined(head, tokens[k + 1]);
    const here = scope.filter((s) => s.branch === head.branch);
    const owner = dotted ? scoped(v, here, key(head)) : null;
    const field = head.depth > 0 && word(tokens[k + 1], "FROM");      // EPOCH in EXTRACT(EPOCH FROM d)
    if (head.sub || field || (head.quoted && !isClosed(text, head)) || (owner === null && isValue(k))) {
      for (let at = k; tokens[at] !== undefined && (at === k || isName(tokens[at])); at += 2) {
        tokens[at].kind = "identifier";
        if (!isDot(tokens[at + 1]) || !joined(tokens[at], tokens[at + 1])) break;
      }
      return;
    }
    head.pathFrom = head.from;
    let entry = null;
    if (owner !== null) {
      head.kind = "target";
      entry = owner.entry;
    } else {
      const owners = here.filter((s) => s.entry !== null
        && lookup(v, s.entry.attributes, key(head), head.quoted === true) !== null);
      if (owners.length) {
        head.kind = "attribute";
        head.attribute = lookup(v, owners[0].entry.attributes, key(head), head.quoted === true);
        if (owners.length > 1 && !usingList(k)) {
          head.warning = nameOf(text, head, v) + " is in " + sentence(owners.map(scopeName), "and");
        }
      } else if (!dotted && scoped(v, here, key(head)) !== null) {
        head.kind = "target";
      } else {
        head.kind = "identifier";
        if (dotted && v.targets.size) {
          head.problem = "unknown table or alias " + nameOf(text, head, v);
        } else if (!dotted && knownIn(here) && !outputs.some((o) => sameName(v, o, key(head)))) {
          head.problem = "unknown column " + nameOf(text, head, v) + " of " + sentence(here.map(scopeName), "or");
        }
      }
    }
    for (let at = k, t = head; ;) {
      const dot = tokens[at + 1];
      if (!isDot(dot) || !joined(t, dot)) break;
      const after = tokens[at + 2];
      const more = isName(after) && joined(dot, after);
      if (t !== head || owner === null) {
        if (t.attribute !== undefined && t.attribute.target === null) {
          (more ? after : dot).problem = nameOf(text, t, v) + " is not a reference";
        }
        entry = t.attribute !== undefined && t.attribute.target !== null
          ? v.targets.get(t.attribute.target) || null : null;
      }
      if (!more) break;
      at += 2;
      t = after;
      t.pathFrom = head.from;
      const attribute = entry === null ? null : lookup(v, entry.attributes, key(t), t.quoted === true);
      t.kind = attribute !== null ? "attribute" : "identifier";
      if (attribute !== null) {
        t.attribute = attribute;
      } else if (entry !== null && entry.attributes.size) {
        t.problem = "unknown column " + nameOf(text, t, v) + " of " + entry.name;
      }
    }
  });
  return { target: scope.length ? scope[0].entry : null, scope };
}

// ------------------------------------------------------------------------------------------------ query: completion

/** The clauses whose expressions name the target's attributes (spec §3.3), SQL's ON, GROUP BY and HAVING too. */
const EXPRESSION_CLAUSES = new Set(["SELECT", "WHERE", "ORDER BY", "SET", "ON", "GROUP BY", "HAVING"]);
/** The kinds of a token that is a word being typed. */
const WORDS = new Set(["keyword", "function", "target", "attribute", "identifier"]);

/** The clause phrase that starts at token {@code k}, as its list of words, the longest one; null when none does. */
const clauseAt = (v, tokens, k) => v.clauses.find((words) => words.every((w, i) => tokens[k + i] !== undefined
  && tokens[k + i].kind === "keyword" && tokens[k + i].word === w)) || null;

/** The clause the tokens before index {@code end} leave open: the last clause phrase, such as "ORDER BY", or null. */
function clauseBefore(v, tokens, end) {
  let clause = null;
  for (let k = 0; k < end; k++) {
    const words = clauseAt(v, tokens, k);
    if (words !== null && k + words.length <= end) {
      clause = words.join(" ");
      k += words.length - 1;
    }
  }
  return clause;
}

/** The completion items of the attributes of {@code entry}, in its order. */
const attributeItems = (entry) => [...entry.attributes.values()].map((a) => ({ insert: a.name, label: a.name,
  detail: a.detail, kind: "attribute" }));

/**
 * The completion at {@code caret} (spec §3.3): { from, to, items }, from-to the word being typed (a path's last
 * segment only), items filtered by it ignoring case: after a targetAfter word the targets; after "name." the
 * attributes of the target it refers to; in a SELECT, WHERE, ORDER BY or SET clause of a known target its
 * attributes, self, the functions (inserted with "(" and the caret inside) and the other keywords; anywhere else the
 * keywords. null in a string, a number or a parameter, or with nothing to offer.
 */
function completeQuery(text, caret, data) {
  const { v, tokens, comments, target, scope } = read(text, data);
  if (comments.some((c) => c.from < caret && (caret < c.to || (caret === c.to && (c.open || text[c.from] === "-"))))) {
    return null;
  }
  const current = tokens.find((t) => t.from < caret && caret <= t.to) || null;
  const word = current !== null && WORDS.has(current.kind) ? current : null;
  if (current !== null && word === null && current.kind !== "punct" && current.kind !== "operator") return null;
  // a quoted name being typed is replaced whole once it is closed, up to the caret while it is not
  const quoted = word !== null && word.quoted === true;
  const from = word !== null ? word.from : caret;
  const to = word !== null && (!quoted || isClosed(text, word)) ? word.to : caret;
  let p = -1;
  while (p + 1 < tokens.length && tokens[p + 1].to <= from) p++;
  const previous = tokens[p];
  let items;
  if (v.aliases) {
    // in quotes, a name is typed: no keyword, no function
    items = sqlItems(text, v, tokens, scope, target, p, from, to)
      .filter((item) => !quoted || item.kind === "target" || item.kind === "attribute");
  } else if (previous !== undefined && previous.kind === "punct" && text[previous.from] === "."
    && previous.to === from) {
    const owner = tokens[p - 1];
    const entry = owner === undefined || owner.to !== previous.from ? null : owner.self ? target
      : owner.attribute !== undefined && owner.attribute.target !== null
        ? v.targets.get(owner.attribute.target) || null : null;
    items = entry !== null ? attributeItems(entry) : [];
  } else if (previous !== undefined && previous.kind === "keyword" && v.targetAfter.has(previous.word)) {
    items = [...v.targets.values()].map((t) => ({ insert: t.name, label: t.name, detail: t.detail, kind: "target" }));
  } else {
    const keywords = v.keywordList.map((k) => ({ insert: k, label: k, detail: "keyword", kind: "keyword" }));
    if (target !== null && EXPRESSION_CLAUSES.has(clauseBefore(v, tokens, p + 1))) {
      const call = text[to] === "(";
      items = [...attributeItems(target),
        ...(v.self === null ? [] : [{ insert: v.self, label: v.self, detail: "the " + target.name + " itself",
          kind: "keyword" }]),
        ...v.functionList.map((f) => call ? { insert: f, label: f, detail: "function", kind: "function" }
          : { insert: f + "()", label: f, detail: "function", kind: "function", caret: f.length + 1 }),
        ...keywords.filter((k) => !v.functions.has(k.label) && (v.self === null || k.label !== v.self.toUpperCase()))];
    } else {
      items = keywords;
    }
  }
  const prefix = text.slice(quoted ? from + 1 : from, caret).toLowerCase();
  items = items.filter((item) => item.label.toLowerCase().startsWith(prefix));
  return items.length ? { from, to, items } : null;
}

/**
 * {@code name} as a SQL query writes it (SQL spec §3): between the dialect's identifier quotes, a quote inside it
 * doubled, when it is no plain name (letters, digits and _, not first a digit), when it is a keyword, or when the
 * database would store it otherwise (a keyword is quoted only when the dialect reserves it, when it lists its
 * reserved words); as it is when none of these holds, or when the dialect quotes no name.
 */
function written(v, name) {
  const q = v.identifierQuote;
  const upper = name.toUpperCase();
  const reserved = v.reserved !== null ? v.reserved.has(upper) : v.keywords.has(upper);
  if (q === null || (/^[\p{L}_][\p{L}\p{N}_]*$/u.test(name) && !reserved
    && folded(v, name) === name)) return name;
  return q + name.replaceAll(q, q + q) + q;
}

/** A target as a SQL query writes it: a table of another schema as schema.name, each part as written() says. */
const writtenTarget = (v, t) => t.schema !== null && t.name.startsWith(t.schema + ".")
  ? written(v, t.schema) + "." + written(v, t.name.slice(t.schema.length + 1)) : written(v, t.name);

/** The completion items of the columns of {@code entry}, each as SQL writes it, its table after its detail if any. */
const columnItems = (v, entry, table) => [...entry.attributes.values()].map((a) => ({ insert: written(v, a.name),
  label: a.name, detail: table === null ? a.detail : (a.detail ? a.detail + " · " : "") + table, kind: "attribute" }));

/**
 * The completion items of a SQL query (SQL spec §3), the word being typed at {@code from}-{@code to}, after token
 * {@code p}: after "alias." or "table." that table's columns, after "schema." where a target goes that schema's
 * tables; where a target goes the targets; in a SELECT, ON, WHERE, GROUP BY, HAVING, ORDER BY or SET clause with a
 * known target in scope, the aliases and the targets in scope, the columns of each with its table in their detail,
 * self when the dialect has one, the functions and the other keywords; anywhere else the keywords. Each name is
 * inserted as the database needs it.
 */
function sqlItems(text, v, tokens, statementScope, target, p, from, to) {
  const previous = tokens[p];
  // only the targets of the branch of a UNION, INTERSECT or EXCEPT the caret is in
  const scope = previous === undefined ? statementScope : statementScope.filter((s) => s.branch === previous.branch);
  const punctIs = (t, c) => t !== undefined && t.kind === "punct" && text[t.from] === c;
  const keywords = v.keywordList.map((k) => ({ insert: k, label: k, detail: "keyword", kind: "keyword" }));
  if (punctIs(previous, ".") && previous.to === from) {
    const owner = tokens[p - 1];
    if (owner === undefined || owner.to !== previous.from) return [];
    if (owner.position === "target") {
      const schema = keyOf(text, owner, v) + ".";
      return [...v.targets.values()].filter((t) => t.name.startsWith(schema)).map((t) => ({
        insert: written(v, t.name.slice(schema.length)), label: t.name.slice(schema.length), detail: t.detail,
        kind: "target" }));
    }
    const s = owner.attribute === undefined ? scoped(v, scope, keyOf(text, owner, v)) : null;
    const entry = s !== null ? s.entry : owner.attribute !== undefined && owner.attribute.target !== null
      ? v.targets.get(owner.attribute.target) || null : null;
    return entry === null ? [] : columnItems(v, entry, null);
  }
  const outer = previous !== undefined && previous.depth === 0;
  if (outer && ((previous.kind === "keyword" && v.targetAfter.has(previous.word))
    || (punctIs(previous, ",") && clauseBefore(v, tokens, p + 1) === "FROM"))) {
    return [...v.targets.values()].map((t) => ({ insert: writtenTarget(v, t), label: t.name, detail: t.detail,
      kind: "target" }));
  }
  const known = scope.filter((s) => s.entry !== null);
  if (!known.length || !EXPRESSION_CLAUSES.has(clauseBefore(v, tokens, p + 1))) return keywords;
  const call = text[to] === "(";
  const aliases = scope.filter((s) => s.written !== null).map((s) => ({ insert: written(v, s.written),
    label: s.written, detail: "alias of " + s.label, kind: "target" }));
  const targets = new Map();
  for (const s of scope) {
    if (!s.derived && !targets.has(s.label)) {
      targets.set(s.label, { insert: s.entry !== null ? writtenTarget(v, s.entry) : s.label, label: s.label,
        detail: s.entry !== null ? s.entry.detail : "", kind: "target" });
    }
  }
  const entries = [...new Set(known.map((s) => s.entry))];
  return [...aliases, ...targets.values(), ...entries.flatMap((entry) => columnItems(v, entry, entry.name)),
    ...(v.self === null || target === null ? [] : [{ insert: v.self, label: v.self,
      detail: "the " + target.name + " itself", kind: "keyword" }]),
    ...v.functionList.map((f) => call ? { insert: f, label: f, detail: "function", kind: "function" }
      : { insert: f + "()", label: f, detail: "function", kind: "function", caret: f.length + 1 }),
    ...keywords.filter((k) => !v.functions.has(k.label) && (v.self === null || k.label !== v.self.toUpperCase()))];
}

// ------------------------------------------------------------------------------------------------ query: diagnostics

/**
 * The errors of a query (spec §3.4), in the order of the text: an unknown target, an unknown attribute of the target
 * or of the target a reference leads to, a path through an attribute that is no reference, an unterminated string, a
 * parenthesis never closed or closing none. Without a vocabulary, or a known target, no attribute is checked; the
 * grammar never is: the server judges it when the query runs. SQL adds (SQL spec §3) an unknown table or alias before
 * a dot, an unterminated quoted name or comment, and a warning for a column two targets in scope have, named alone.
 */
function diagnoseQuery(text, data) {
  const out = [];
  const error = (t, message) => out.push({ from: t.from, to: t.to, severity: "error", message });
  const open = [];
  const { tokens, comments } = read(text, data);
  for (const c of comments) if (c.open) error(c, "unterminated comment");
  for (const t of tokens) {
    if (t.problem !== undefined) error(t, t.problem);
    if (t.warning !== undefined) out.push({ from: t.from, to: t.to, severity: "warning", message: t.warning });
    if (t.kind === "string" && !isClosed(text, t)) error(t, "unterminated string");
    if (t.quoted && !isClosed(text, t)) error(t, "unterminated identifier");
    if (t.kind === "punct" && text[t.from] === "(") open.push(t);
    if (t.kind === "punct" && text[t.from] === ")" && open.pop() === undefined) error(t, "no '(' to close");
  }
  for (const t of open) error(t, "'(' never closed");
  return out.sort((a, b) => a.from - b.from || a.to - b.to);
}

// ------------------------------------------------------------------------------------------------ query: parameters

/** The comparisons through which a parameter takes the type of the attribute it meets. */
const COMPARISONS = new Set(["=", "<>", "!=", "<", ">", "<=", ">="]);

/**
 * The JSON Schema of the params object of a query (spec §3.5): one property per distinct :name, in order of first
 * use, all required, no other. A property's type is the one of the attribute it meets (attr op :p, :p op attr, SET
 * attr = :p, BETWEEN), a string for LIKE, an array of it for IN; its description says where it is used; a parameter
 * used twice keeps its first typed use; any other use takes any value. A positional parameter (?1) has no key.
 */
function parametersOf(text, data) {
  const { v, tokens } = read(text, data);
  const properties = new Map();
  const typed = new Set();
  tokens.forEach((t, k) => {
    if (t.kind !== "parameter" || text[t.from] !== ":") return;
    const name = text.slice(t.from + 1, t.to);
    const use = useOf(text, v, tokens, k);
    if (!properties.has(name) || (!typed.has(name) && use.type !== undefined)) properties.set(name, use);
    if (use.type !== undefined) typed.add(name);
  });
  return { type: "object", properties: Object.fromEntries(properties), required: [...properties.keys()],
    additionalProperties: false };
}

/**
 * The schema of the parameter at token {@code k}, from the tokens around it: { type, format, enum, description } as
 * its attribute has them, or {} when it meets none.
 */
function useOf(text, v, tokens, k) {
  const keyword = (i, word) => tokens[i] !== undefined && tokens[i].kind === "keyword" && tokens[i].word === word;
  const comparison = (i) => tokens[i] !== undefined && tokens[i].kind === "operator"
    && COMPARISONS.has(text.slice(tokens[i].from, tokens[i].to));
  // the path that ends at token i, or starts there when forward; null when it resolves to no attribute
  const path = (i, forward) => {
    let end = i;
    while (forward && tokens[end + 2] !== undefined && tokens[end + 2].pathFrom === tokens[i].from) end += 2;
    const t = tokens[end];
    return t !== undefined && t.attribute !== undefined ? { attribute: t.attribute, text: text.slice(t.pathFrom, t.to) }
      : null;
  };
  const not = (i) => keyword(i, "NOT") ? i - 1 : i;
  const typeOf = (a) => Object.fromEntries([["type", a.type], ["format", a.format], ["enum", a.enum]]
    .filter(([, value]) => value !== null));
  const described = (schema, description) => ({ ...schema, description });
  const kind = (a) => a.format !== null ? " (" + a.format + ")" : a.type !== null ? " (" + a.type + ")" : "";
  let met;
  if (comparison(k - 1) && (met = path(k - 2, false)) !== null) {
    const set = text.slice(tokens[k - 1].from, tokens[k - 1].to) === "=" && clauseBefore(v, tokens, k) === "SET";
    return described(typeOf(met.attribute), set ? "new value of " + met.text
      : "compared with " + met.text + kind(met.attribute));
  }
  if (comparison(k + 1) && (met = path(k + 2, true)) !== null) {
    return described(typeOf(met.attribute), "compared with " + met.text + kind(met.attribute));
  }
  if (keyword(k - 1, "LIKE") && (met = path(not(k - 2), false)) !== null) {
    return described({ type: "string" }, "pattern for " + met.text);
  }
  if (keyword(k - 1, "BETWEEN") && (met = path(not(k - 2), false)) !== null) {
    return described(typeOf(met.attribute), "lower bound of " + met.text + kind(met.attribute));
  }
  if (keyword(k - 1, "AND") && keyword(k - 3, "BETWEEN") && (met = path(not(k - 4), false)) !== null) {
    return described(typeOf(met.attribute), "upper bound of " + met.text + kind(met.attribute));
  }
  if (keyword(k - 1, "IN") && (met = path(not(k - 2), false)) !== null) {
    return described({ type: "array", items: typeOf(met.attribute) }, "list of " + met.text + " values");
  }
  return {};
}

// ------------------------------------------------------------------------------------------------ query: formatting

/** The words that may come before SQL's JOIN, the first of which starts the join's line. */
const JOIN_WORDS = new Set(["LEFT", "RIGHT", "INNER", "OUTER", "FULL", "CROSS", "NATURAL"]);

/**
 * {@code text} with its keywords and functions in capitals (self as the dialect writes it), each clause on a line of
 * its own, AND and OR on an indented line of their own (the AND of a BETWEEN stays on its line), one space between
 * tokens but around a dot, inside parentheses, before a comma and after a sign; strings, numbers, parameters and
 * names copied as written. In SQL (SQL spec §3) only the outer level's clauses start a line, a join's line starts
 * with its LEFT, INNER… and holds its ON, a cast's :: takes no space, quoted names and comments are copied as
 * written, and what follows a -- comment starts a line. Throws, saying where, on an unterminated string, quoted name
 * or comment.
 */
function formatQuery(text, data) {
  const { v, tokens, comments } = read(text, data);
  const open = tokens.find((t) => t.kind === "string" && !isClosed(text, t));
  if (open !== undefined) throw new Error("line " + lineOf(text, open.from) + ": unterminated string");
  const name = tokens.find((t) => t.quoted && !isClosed(text, t));
  if (name !== undefined) throw new Error("line " + lineOf(text, name.from) + ": unterminated identifier");
  const comment = comments.find((c) => c.open);
  if (comment !== undefined) throw new Error("line " + lineOf(text, comment.from) + ": unterminated comment");
  const stream = comments.length ? [...tokens, ...comments].sort((a, b) => a.from - b.from) : tokens;
  const joinAt = (k) => {
    for (let i = k; stream[i] !== undefined && stream[i].kind === "keyword"; i++) {
      if (stream[i].word === "JOIN") return true;
      if (!JOIN_WORDS.has(stream[i].word)) return false;
    }
    return false;
  };
  let out = "";
  let between = false;        // a BETWEEN waits for its AND
  let glue = true;            // the previous token takes no space after it: "(", "." or a sign
  let call = false;           // the previous token is a function: its "(" follows it
  let joining = false;        // a LEFT, INNER… started a line that waits for its JOIN
  let afterLine = false;      // the previous piece is a -- comment: the next one starts a line
  for (let k = 0; k < stream.length; k++) {
    const t = stream[k];
    if (t.kind === "comment") {
      out += (out === "" ? "" : afterLine ? "\n" : " ") + text.slice(t.from, t.to);
      afterLine = text[t.from] === "-";
      glue = false;
      call = false;
      continue;
    }
    const c = t.kind === "punct" || t.kind === "operator" ? text.slice(t.from, t.to) : null;
    const keyword = t.kind === "keyword" ? t.word : null;
    const clause = keyword !== null && (!v.aliases || t.depth === 0) ? clauseAt(v, stream, k) : null;
    let piece = t.self ? v.self : keyword !== null || t.kind === "function" ? t.word : text.slice(t.from, t.to);
    let separator = glue || c === "," || c === ")" || c === "." || c === "::" || (c === "(" && call) ? "" : " ";
    if (clause !== null) {
      piece = clause.join(" ");
      k += clause.length - 1;
      separator = joining || (v.aliases && piece === "ON") ? " " : "\n";
      between = false;
      joining = false;
    } else if (v.aliases && keyword !== null && JOIN_WORDS.has(keyword) && !joining && t.depth === 0 && joinAt(k)) {
      separator = "\n";
      joining = true;
    } else if (keyword === "OR" || (keyword === "AND" && !between)) {
      separator = "\n" + INDENT;
    } else if (keyword === "AND" || keyword === "BETWEEN") {
      between = keyword === "BETWEEN";
    }
    if (afterLine && !separator.startsWith("\n")) separator = "\n";
    afterLine = false;
    const sign = (c === "-" || c === "+") && (out === "" || ["operator", "keyword"].includes(stream[k - 1].kind)
      || (stream[k - 1].kind === "punct" && "(,".includes(text[stream[k - 1].from])));
    glue = c === "(" || c === "." || c === "::" || sign;
    call = t.kind === "function";
    out += (out === "" ? "" : separator) + piece;
  }
  return out;
}

// ------------------------------------------------------------------------------------------------ the query language

/** A query, its data the language a panel publishes (spec §3); every function reads odd data as none. */
const QUERY = Object.freeze({
  id: "query",
  tokenize(text, data) {
    const { tokens, comments } = read(text, data);
    const all = comments.length ? [...tokens, ...comments].sort((a, b) => a.from - b.from) : tokens;
    return all.map(({ from, to, kind, quoted }) => quoted ? { from, to, kind, quoted } : { from, to, kind });
  },
  diagnose: diagnoseQuery,
  complete: completeQuery,
  format: formatQuery,
  parameters: parametersOf,
  pairs: Object.freeze(["()", "''"]),
  /** The pairs with {@code data}: parentheses, the dialect's quote, and its identifier quote when it has one. */
  pairsOf(data) {
    const v = vocabulary(data);
    return ["()", v.quote + v.quote, ...(v.identifierQuote === null ? [] : [v.identifierQuote + v.identifierQuote])];
  },
});

/** The query language (spec §3), with the contract of jsonLanguage plus parameters(text, data). */
export function queryLanguage() {
  return QUERY;
}

// ------------------------------------------------------------------------------------------------ rows

/** Whether {@code v} is a value a row may hold: null, a boolean, a number or a string. */
const isCell = (v) => v === null || typeof v === "boolean" || typeof v === "number" || typeof v === "string";

/**
 * The body of a result of rows (SQL spec §2), { columns: [{ name, type }], rows, more }, read from its text; null when
 * it is not of that shape: columns a list of names and types, rows a list of lists of one value per column, each
 * null, a boolean, a number or a string, more a boolean. An integer past 2^53 is kept as the text the server wrote
 * where the engine gives a value's source, never rounded.
 */
export function readRows(text) {
  let body;
  try {
    body = JSON.parse(text, (key, value, context) => typeof value === "number" && !Number.isSafeInteger(value)
      && context && typeof context.source === "string" && /^-?\d+$/.test(context.source) ? context.source : value);
  } catch (unreadable) {
    return null;
  }
  if (!isObject(body) || !Array.isArray(body.columns) || !Array.isArray(body.rows)
    || typeof body.more !== "boolean") return null;
  const columns = body.columns;
  if (!columns.every((c) => isObject(c) && typeof c.name === "string" && typeof c.type === "string")) return null;
  if (!body.rows.every((row) => Array.isArray(row) && row.length === columns.length && row.every(isCell))) {
    return null;
  }
  const menu = Array.isArray(body.menu) ? body.menu.filter(isMenuEntry)
    .map((m) => ({ label: m.label, action: m.action, arguments: m.arguments })) : [];
  return { columns: columns.map((c) => ({ name: c.name, type: c.type })), rows: body.rows, more: body.more, menu };
}

/** An entry of a rows result's menu: a label, the id of an action of the panel, and a JSON object of its arguments. */
const isMenuEntry = (m) => isObject(m) && typeof m.label === "string" && m.label.trim() !== ""
  && typeof m.action === "string" && /^[a-z][a-z0-9.-]{0,39}$/.test(m.action) && isObject(m.arguments);

/** A selected cell as a query literal: 'it''s', the exact digits of a number, TRUE, FALSE or NULL. */
function queryLiteral(cell) {
  if (cell === null) return "NULL";
  if (typeof cell === "boolean") return cell ? "TRUE" : "FALSE";
  if (isObject(cell) && typeof cell.digits === "string") return cell.digits;
  return "'" + String(cell).replaceAll("'", "''") + "'";
}

/**
 * The arguments a menu entry of a rows result fills for the selected rows at {@code picked}: a copy of
 * {@code entry.arguments} in which each ${name} inside a string, at any depth, {@code name} a column of the result,
 * becomes the literals of that column for those rows, in the rows' order, joined with ", " (queryLiteral). A ${name}
 * that names no column stays. {@code text} is the result's body, read again so that a number keeps its exact digits,
 * an integer past 2^53 included; null when it is no rows body.
 */
export function menuArguments(entry, text, picked) {
  let body;
  try {
    body = JSON.parse(text, (key, value, context) => typeof value === "number"
      ? { digits: context && typeof context.source === "string" ? context.source : String(value) } : value);
  } catch (unreadable) {
    return null;
  }
  if (!isObject(body) || !Array.isArray(body.columns) || !Array.isArray(body.rows)) return null;
  const rows = [...new Set(picked)].filter((r) => Number.isInteger(r) && r >= 0 && r < body.rows.length)
    .sort((a, b) => a - b);
  const columns = new Map();
  body.columns.forEach((c, i) => { if (isObject(c) && !columns.has(c.name)) columns.set(c.name, i); });
  const fill = (text) => text.replace(/\$\{([^}]*)\}/g, (whole, name) => columns.has(name)
    ? rows.map((r) => queryLiteral(body.rows[r][columns.get(name)])).join(", ") : whole);
  const walk = (value) => {
    if (typeof value === "string") return fill(value);
    if (Array.isArray(value)) return value.map(walk);
    return isObject(value) ? Object.fromEntries(Object.entries(value).map(([k, v]) => [k, walk(v)])) : value;
  };
  return walk(entry.arguments);
}

/**
 * {@code rows}, a value of readRows, as RFC 4180 CSV: the names of the columns, then each row, every line ended by
 * CRLF; a field holding a comma, a quote or a line end quoted, its quotes doubled; null an empty field, an empty
 * string two quotes, so that the two stay apart; a number and a boolean as JSON writes them. A string a spreadsheet
 * would read as a formula gets a ' first, the rule of dev-console-panels.adoc (ActionResult.CSV): one that starts
 * with = + - @, their fullwidth forms, a tab or a CR, after any characters up to U+0020 and apostrophes.
 */
export function rowsCsv(rows) {
  const formula = (s) => {
    for (const c of s) {
      if ("=+-@\t\r＝＋－＠".includes(c)) return true;
      if (c > " " && c !== "'") return false;
    }
    return false;
  };
  const field = (v) => {
    if (v === null) return "";
    const s = typeof v === "string" && formula(v) ? "'" + v : String(v);
    return s === "" || /[",\r\n]/.test(s) ? "\"" + s.replaceAll("\"", "\"\"") + "\"" : s;
  };
  return [rows.columns.map((c) => field(c.name)), ...rows.rows.map((row) => row.map(field))]
    .map((fields) => fields.join(",") + "\r\n").join("");
}

// ------------------------------------------------------------------------------------------------ the panel's choice

/** The rule of an argument name, PanelSample.requireKey's. */
const KEY = /^[a-z][a-z0-9.-]{0,39}$/;

/**
 * The one choice a snapshot panel offers above its sub-tabs, { argument, label }: the action argument it fills and
 * what the dropdown is called; null when the panel declares none, or one of another shape.
 */
export function selectorOf(panel) {
  const s = isObject(panel) ? panel.selector : null;
  if (!isObject(s) || typeof s.argument !== "string" || !KEY.test(s.argument)) return null;
  if (typeof s.label !== "string" || !s.label.trim()) return null;
  return { argument: s.argument, label: s.label };
}

/** The choices of a snapshot panel: the names of its sample's groups, in order; none when its sample failed. */
export function choicesOf(panel) {
  const sample = isObject(panel) ? panel.sample : null;
  if (!isObject(sample) || sample.error || !Array.isArray(sample.groups)) return [];
  return sample.groups.filter((g) => isObject(g) && typeof g.name === "string" && g.name).map((g) => g.name);
}

/** The choice to show: {@code kept} while it is one of {@code choices}, else the first; null when there is none. */
export function pickChoice(choices, kept) {
  if (choices.includes(kept)) return kept;
  return choices.length ? choices[0] : null;
}

/** The arguments the form of {@code action} shows: all of them but the one {@code selector} fills. */
export function formArguments(action, selector) {
  const all = Array.isArray(action.arguments) ? action.arguments : [];
  return selector ? all.filter((a) => a.name !== selector.argument) : all;
}

/** Whether {@code action} declares the argument {@code selector} fills, which the page then sends for it. */
export function takesChoice(action, selector) {
  return !!selector && Array.isArray(action.arguments) && action.arguments.some((a) => a.name === selector.argument);
}

/**
 * Whether {@code action} is offered while {@code choice} is selected: always, unless it declares the argument
 * {@code selector} fills with allowed values that leave the choice out, as an action a panel gives one item only.
 */
export function offersChoice(action, selector, choice) {
  if (!selector || choice === null || !Array.isArray(action.arguments)) return true;
  const argument = action.arguments.find((a) => isObject(a) && a.name === selector.argument);
  return !argument || !Array.isArray(argument.allowed) || argument.allowed.includes(choice);
}

/**
 * The choice a replay of {@code values}, an action's arguments by name, switches the dropdown to: the value of the
 * selector's argument when it is one of {@code choices}; null otherwise, the dropdown staying as it is.
 */
export function replayChoice(values, selector, choices) {
  if (!selector || !isObject(values) || !Object.hasOwn(values, selector.argument)) return null;
  const value = values[selector.argument];
  return choices.includes(value) ? value : null;
}

// ------------------------------------------------------------------------------------------------ a replay's shape

/**
 * The field a replay gives the string argument {@code name}, as valueField says; null for an argument with allowed
 * values ({@code fixed}), which keeps its list. A replay without a shape for it gives a plain text, so that a field an
 * earlier replay turned into a list or a number field takes a text value again.
 */
export function replayField(fixed, shapes, name, current) {
  if (fixed) return null;
  return valueField(isObject(shapes) ? shapes[name] : null, current);
}

// ------------------------------------------------------------------------------------------------ a sample's table

/**
 * For each column of {@code rows}, whether the page aligns it to the right: every cell it has that is not empty is a
 * whole number, and at least one is. A number alone in a column of text stays on the left, where a wide column would
 * otherwise push it out of sight.
 */
export function numericColumns(rows) {
  const numbers = [];
  const seen = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    if (!Array.isArray(row)) continue;
    row.forEach((cell, i) => {
      if (numbers[i] === undefined) numbers[i] = true;
      const text = cell === null || cell === undefined ? "" : String(cell);
      if (text === "") return;
      seen[i] = true;
      if (!/^\d+$/.test(text)) numbers[i] = false;
    });
  }
  return Array.from(numbers, (number, i) => number === true && seen[i] === true);
}

/** What a replay writes in place of a value the table does not show: the field is left empty. */
const MASKED_VALUE = "***";

/**
 * The field a string argument takes for the value {@code current} a replay fills, from the shape the replay's
 * "$shape" member gives that argument (dev-console-panels.adoc, "A replay's shape"): { kind: "choice", options } for
 * "type": "boolean" (true, false) or an "enum" of strings; { kind: "number", step } for "integer" (step 1) or
 * "number" (any); { kind: "text", placeholder } otherwise, the placeholder a string's "description". A current value
 * the choice lacks is added as its last option, and a number field that could not hold it is a text: a replay never
 * loses what it fills. An empty value, or the "***" of a masked one, starts a choice with an empty option, for the
 * user to choose: the mask is never an option.
 */
export function valueField(shape, current) {
  const text = { kind: "text", placeholder: "" };
  if (!isObject(shape)) return text;
  const value = typeof current === "string" && current !== MASKED_VALUE ? current : "";
  if (Array.isArray(shape.enum) || shape.type === "boolean") {
    const options = shape.type === "boolean" ? ["true", "false"] : shape.enum.filter((v) => typeof v === "string");
    if (!options.length) return text;
    // an empty or masked value is no option: the list starts empty, for the user to choose
    if (value === "") options.unshift("");
    else if (!options.includes(value)) options.push(value);
    return { kind: "choice", options };
  }
  if (shape.type === "integer" || shape.type === "number") {
    return value === "" || NUMBER.test(value) ? { kind: "number", step: shape.type === "integer" ? "1" : "any" }
      : text;
  }
  if (shape.type === "string" && typeof shape.description === "string") {
    return { kind: "text", placeholder: shape.description };
  }
  return text;
}

// ------------------------------------------------------------------------------------------------ an edit in place

/** The header of a sample table column whose cells edit a cell of their row in place: PanelSample.EDIT_COLUMN. */
export const EDIT_COLUMN = "edit";

/** The members of an edit cell that are no argument (dev-console-panels.adoc, "An edit column"). */
const EDIT = "$edit";
const EDIT_TARGET = "$column";
const EDIT_UNDO = "$undo";

/** The id and the JSON object of a replay or edit cell, "<action id> <JSON object>"; null for any other text. */
function actionCall(cell) {
  const space = typeof cell === "string" ? cell.indexOf(" ") : -1;
  if (space <= 0 || !KEY.test(cell.slice(0, space))) return null;
  let values;
  try { values = JSON.parse(cell.slice(space + 1)); } catch (unreadable) { return null; }
  return isObject(values) ? { action: cell.slice(0, space), values } : null;
}

/**
 * The arguments of an edit's values but the edited one, each a string, as a prototype-less object: a "$" member is
 * no argument, since an argument name starts with a letter. null when an argument is no string.
 */
function otherArguments(values, edited) {
  const out = Object.create(null);
  for (const [name, value] of Object.entries(values)) {
    if (name.startsWith("$") || name === edited) continue;
    if (typeof value !== "string") return null;
    out[name] = value;
  }
  return out;
}

/**
 * A cell of an EDIT_COLUMN column, read against the table's {@code columns}: { action, argument, column, value, shape,
 * arguments, undo, changed }, where column is the index of the cell that turns into the field, value the edited
 * argument's first value, shape its "$shape", arguments the cell's other arguments and undo the action of the reset,
 * offered when changed. null for a cell that is no edit: no action id, no JSON object, no "$edit" naming an argument
 * of the cell that is a string, an argument that is no string, or no column of that name but the edit column.
 */
export function readEdit(cell, columns) {
  const call = actionCall(cell);
  if (!call || !Array.isArray(columns)) return null;
  const values = call.values;
  const argument = values[EDIT];
  if (typeof argument !== "string" || argument.startsWith("$") || !Object.hasOwn(values, argument)
    || typeof values[argument] !== "string") return null;
  const target = typeof values[EDIT_TARGET] === "string" ? values[EDIT_TARGET] : argument;
  const column = columns.indexOf(target);
  const others = otherArguments(values, argument);
  if (column < 0 || target === EDIT_COLUMN || others === null) return null;
  const shapes = values.$shape;
  const undo = values[EDIT_UNDO];
  return { action: call.action, argument, column, value: values[argument],
    shape: isObject(shapes) && isObject(shapes[argument]) ? shapes[argument] : null, arguments: others,
    undo: typeof undo === "string" && KEY.test(undo) ? undo : null, changed: values.$changed === true };
}

/**
 * The field an edit gives its value, valueField's for the edit's shape, with the value it starts from: the edit's,
 * or empty for a masked one, which the user types again.
 */
export function editField(plan) {
  return { ...valueField(plan.shape, plan.value), value: plan.value === MASKED_VALUE ? "" : plan.value };
}

/** What the tick of an edit sends: the cell's other arguments as they are, the edited one as {@code typed}. */
export function editBody(plan, typed) {
  const body = Object.create(null);
  Object.assign(body, plan.arguments);
  body[plan.argument] = String(typed);
  return body;
}

/**
 * The reset of an edit's row, { action, body }: its undo action with the cell's other arguments; null for a row that
 * did not change, or an edit with no undo.
 */
export function undoCall(plan) {
  if (!plan.undo || !plan.changed) return null;
  return { action: plan.undo, body: Object.assign(Object.create(null), plan.arguments) };
}

/** What an edit stands for across polls: its action and the arguments it sends but the edited one. */
export function editIdentity(plan) {
  const names = Object.keys(plan.arguments).sort((a, b) => a.localeCompare(b));
  return plan.action + " " + JSON.stringify(names.map((name) => [name, plan.arguments[name]]));
}

/**
 * The row of {@code rows}, under {@code columns}, whose edit stands for {@code identity}, wherever a poll moved it;
 * -1 when no row has it any more, and the edit closes.
 */
export function keptEdit(identity, columns, rows) {
  const at = Array.isArray(columns) ? columns.indexOf(EDIT_COLUMN) : -1;
  if (at < 0 || !Array.isArray(rows)) return -1;
  return rows.findIndex((row) => {
    const plan = Array.isArray(row) ? readEdit(row[at], columns) : null;
    return plan !== null && editIdentity(plan) === identity;
  });
}

/** What a key pressed in an edit's field does: "apply" for Enter, "cancel" for Escape, null otherwise. */
export function editKey(key) {
  if (key === "Enter") return "apply";
  return key === "Escape" ? "cancel" : null;
}

/** The tables of a sample, its own scope's and its groups', each { columns, rows }. */
function sampleTables(sample) {
  if (!isObject(sample) || sample.error) return [];
  const scopes = [sample.values, ...(Array.isArray(sample.groups) ? sample.groups.map((g) => isObject(g) && g.values)
    : [])];
  return scopes.filter(Array.isArray).flat()
    .filter((v) => isObject(v) && v.kind === "table" && Array.isArray(v.columns) && Array.isArray(v.rows));
}

/**
 * The actions the rows of a sample's edit columns reach, { edits, undos }, each sorted: those a row edits with, which
 * the panel's bar folds into one line, and those a row resets with, which it leaves out.
 */
export function rowActions(sample) {
  const edits = new Set();
  const undos = new Set();
  for (const table of sampleTables(sample)) {
    const at = table.columns.indexOf(EDIT_COLUMN);
    if (at < 0) continue;
    for (const row of table.rows) {
      const plan = Array.isArray(row) ? readEdit(row[at], table.columns) : null;
      if (!plan) continue;
      edits.add(plan.action);
      if (plan.undo) undos.add(plan.undo);
    }
  }
  const sorted = (set) => [...set].sort((a, b) => a.localeCompare(b));
  return { edits: sorted(edits), undos: sorted(undos) };
}

/**
 * What the console's answer to an action says, { state, summary, answered }: state "ok", "error" or "running";
 * answered when it is the action's own result, which a form shows with its body. The same for a form and a row's tick.
 */
export function actionOutcome(status, answer) {
  const said = isObject(answer) ? answer : {};
  if (status === 200 && typeof said.result === "string") {
    return { state: said.error === true ? "error" : "ok", summary: said.result, answered: true };
  }
  if (status === 500 && typeof said.error === "string") {
    return { state: "error", summary: "failed: " + answer.error, answered: false };
  }
  if (status === 202) {
    return { state: "running", summary: "still running after 60 s: the outcome will show here", answered: false };
  }
  if (status === 409) return { state: "error", summary: "another action of this panel is running", answered: false };
  return { state: "error", summary: "refused (" + status + ")" + (said.text ? ": " + said.text : ""),
    answered: false };
}

// ------------------------------------------------------------------------------------------------ a download

/** The answers saved as a file, by content type: the file's extension and the type of its Blob. */
const DOWNLOADS = new Map([
  ["text/csv", { extension: "csv", blob: "text/csv;charset=utf-8" }],
  ["application/sql", { extension: "sql", blob: "application/sql;charset=utf-8" }],
]);

/**
 * The file an answer of {@code type} is saved as, { extension, blob }: CSV (PanelAction.ActionResult.CSV) and SQL
 * (ActionResult.SQL); null for any other type, an answer the page does not offer to download.
 */
export function downloadOf(type) {
  const download = DOWNLOADS.get(type);
  return download ? { ...download } : null;
}

/**
 * {@code <action id>-<yyyyMMdd-HHmmss>.<extension>}, at the browser's local time {@code now}, the id's characters
 * outside [A-Za-z0-9._-] replaced by "-".
 */
export function downloadName(actionId, now, download) {
  const two = (n) => String(n).padStart(2, "0");
  const stamp = now.getFullYear() + two(now.getMonth() + 1) + two(now.getDate()) + "-" + two(now.getHours())
    + two(now.getMinutes()) + two(now.getSeconds());
  return String(actionId).replace(/[^A-Za-z0-9._-]/g, "-") + "-" + stamp + "." + download.extension;
}

// ------------------------------------------------------------------------------------------------ a graph

/** The most characters of a label or kind a box shows; a longer one is cut with "…", whole in its title. */
const BOX_CHARS = 40;
/** A box's height: its label, then its kind dimmed under it. */
const BOX_HEIGHT = 44;
/** The room between two boxes of a layer, between two layers, and between two parts of a graph. */
const BOX_GAP = 40;
const LAYER_GAP = 70;
const PART_GAP = 60;
/** The room around the drawing, wider than a loop reaches. */
const MARGIN = 24;
/** The width of a character of the boxes' monospace font, at the page's 12 px. */
const CHAR_WIDTH = 7.2;
/** How far right of its box a self-edge's loop reaches, and how far apart edges between the same boxes run. */
const LOOP = 22;
const PARALLEL = 12;
/** How far under its layer the first lane runs of a line between two boxes of that layer that are not side by side. */
const DETOUR = 12;
/** How far from the corners of a box a line leaves it by its top or its bottom. */
const INSET = 8;
/** The width of a character of an edge's label, at the page's 11 px, and the height of its line. */
const LABEL_CHAR = 6.6;
const LABEL_HEIGHT = 13;

/** {@code text} cut to BOX_CHARS characters with "…", never half a character. */
function boxText(text) {
  if (text.length <= BOX_CHARS) return text;
  const high = /[\uD800-\uDBFF]/.test(text[BOX_CHARS - 2]);
  return text.slice(0, high ? BOX_CHARS - 2 : BOX_CHARS - 1) + "…";
}

const isFact = (f) => Array.isArray(f) && f.length === 2 && typeof f[0] === "string" && typeof f[1] === "string";
const isNode = (n) => isObject(n) && typeof n.id === "string" && n.id !== "" && typeof n.label === "string"
  && typeof n.kind === "string" && Array.isArray(n.facts) && n.facts.every(isFact);

/**
 * The body of a graph result (PanelAction.ActionResult.GRAPH): {nodes: [{id, label, kind, facts: [[name, value]]}],
 * edges: [{from, to, label, arrow, dashed}]}, or null when {@code text} is not that shape, gives an id twice, or has
 * an edge to a node it does not give: the page then shows it as any other JSON.
 */
export function readGraph(text) {
  let body;
  try {
    body = JSON.parse(text);
  } catch (unreadable) {
    return null;
  }
  if (!isObject(body) || !Array.isArray(body.nodes) || !Array.isArray(body.edges)) return null;
  const ids = new Set();
  const nodes = [];
  for (const n of body.nodes) {
    if (!isNode(n) || ids.has(n.id)) return null;
    ids.add(n.id);
    nodes.push({ id: n.id, label: n.label, kind: n.kind, facts: n.facts.map((f) => [f[0], f[1]]) });
  }
  const edges = [];
  for (const e of body.edges) {
    if (!isObject(e) || !ids.has(e.from) || !ids.has(e.to) || typeof e.label !== "string"
      || typeof e.arrow !== "boolean" || typeof e.dashed !== "boolean") return null;
    edges.push({ from: e.from, to: e.to, label: e.label, arrow: e.arrow, dashed: e.dashed });
  }
  return { nodes, edges };
}

/** The node indexes of each part of the graph, the nodes linked to one another, in the order of their first node. */
function graphParts(count, around) {
  const part = new Array(count).fill(-1);
  const parts = [];
  for (let first = 0; first < count; first++) {
    if (part[first] >= 0) continue;
    const members = [first];
    part[first] = parts.length;
    for (let q = 0; q < members.length; q++) {
      for (const [v] of around[members[q]]) {
        if (part[v] < 0) {
          part[v] = parts.length;
          members.push(v);
        }
      }
    }
    parts.push(members);
  }
  return parts;
}

/**
 * The layers of one part, top first, each a list of node indexes: a breadth-first walk from its most linked node
 * (the first of them on a tie) puts each newly met node one layer below the node it was met from, except the parent
 * of an arrow that is not dashed, which goes one layer above, as a superclass above its subclass.
 */
function partLayers(members, around, nodes) {
  let root = members[0];
  for (const m of members) {
    if (around[m].length > around[root].length || (around[m].length === around[root].length && m < root)) root = m;
  }
  const layer = new Map([[root, 0]]);
  const met = [root];
  for (let q = 0; q < met.length; q++) {
    const u = met[q];
    for (const [v, e] of around[u]) {
      if (layer.has(v)) continue;
      const parent = e.arrow && !e.dashed && e.from === nodes[u].id && e.to === nodes[v].id;
      layer.set(v, layer.get(u) + (parent ? -1 : 1));
      met.push(v);
    }
  }
  const top = Math.min(...layer.values());
  const layers = [];
  for (const v of met) {
    const l = layer.get(v) - top;
    (layers[l] ||= []).push(v);
  }
  return layers;
}

/**
 * Links slots {@code a} and {@code b} for the sweeps: when their layers are more than one apart, through a new
 * waypoint in each layer between them, a slot as narrow as a line that keeps the line off the boxes of that layer.
 * Answers the waypoints, from a to b.
 */
function link(a, b, where, slots, near) {
  const { layers, l: from } = where[a];
  const to = where[b].l;
  const step = Math.sign(to - from);
  const passed = [];
  let previous = a;
  for (let l = from + step; l !== to; l += step) {
    const w = slots.length;
    slots.push({ x: 0, y: 0, w: 0, h: BOX_HEIGHT });
    near.push([]);
    layers[l].push(w);
    near[previous].push(w);
    near[w].push(previous);
    passed.push(w);
    previous = w;
  }
  near[previous].push(b);
  near[b].push(previous);
  return passed;
}

/** Orders each layer by the mean position of its neighbours in the layer {@code step} away, keeping ties in order. */
function sweep(layers, near, step) {
  const position = new Map();
  layers.forEach((row) => row.forEach((v, i) => position.set(v, i)));
  const range = step > 0 ? [...layers.keys()].slice(1) : [...layers.keys()].reverse().slice(1);
  for (const l of range) {
    const other = layers[l - step];
    const inOther = new Set(other);
    const row = layers[l];
    const weight = new Map();
    for (const v of row) {
      const close = near[v].filter((u) => inOther.has(u)).map((u) => position.get(u));
      weight.set(v, close.length ? close.reduce((a, b) => a + b, 0) / close.length
        : position.get(v) * (other.length - 1) / Math.max(1, row.length - 1));
    }
    row.sort((a, b) => weight.get(a) - weight.get(b) || position.get(a) - position.get(b));
    row.forEach((v, i) => position.set(v, i));
  }
}

/** The room right of each box that its loops and their labels take: LOOP, and PARALLEL more for each further loop. */
function loopRooms(edges, index, count) {
  const room = new Array(count).fill(0);
  const loops = new Array(count).fill(0);
  for (const e of edges) {
    const a = index.get(e.from);
    if (a === index.get(e.to)) {
      room[a] = Math.max(room[a], LOOP + loops[a] * PARALLEL + 4 + Math.round(LABEL_CHAR * e.label.length));
      loops[a] += 1;
    }
  }
  return room;
}

/**
 * Puts the slots of one part's layers, boxes and waypoints, in rows from {@code left}, each row centred and each
 * box followed by the room of its loops, and notes in {@code before} how many boxes are left of each box in its row.
 * Answers the part's width.
 */
function placePart(layers, slots, room, before, left) {
  const taken = (v) => slots[v].w + (v < room.length ? room[v] : 0);
  const widths = layers.map((row) => row.reduce((sum, v) => sum + taken(v), 0) + BOX_GAP * (row.length - 1));
  const width = Math.max(...widths);
  layers.forEach((row, l) => {
    let x = left + Math.round((width - widths[l]) / 2);
    let boxes = 0;
    for (const v of row) {
      slots[v].x = x;
      slots[v].y = MARGIN + l * (BOX_HEIGHT + LAYER_GAP);
      if (v < before.length) {
        before[v] = boxes;
        boxes += 1;
      }
      x += taken(v) + BOX_GAP;
    }
  });
  return width;
}

const round = (v) => Math.round(v * 10) / 10;
const middle = (box) => box.x + box.w / 2;
/** The border of {@code box} that faces a slot whose top is at {@code y}: its bottom for a slot below, else its top. */
const facing = (box, y) => (y > box.y ? box.y + box.h : box.y);
/** How far off the middle of a side {@code size} long the {@code k}-th of {@code n} lines between two boxes runs. */
const offset = (k, n, size) => Math.max(-(size / 2 - 2), Math.min(size / 2 - 2, (k - (n - 1) / 2) * PARALLEL));

/**
 * {@code edge} drawn along {@code points}, from a border of its first box to one of its second, its label at the middle
 * of piece {@code at}.
 */
function polyline(edge, points, at) {
  const p = points[at];
  const q = points[at + 1];
  const first = points[0];
  const last = points.at(-1);
  const lx = round((p.x + q.x) / 2);
  return { from: edge.from, to: edge.to, label: edge.label, arrow: edge.arrow, dashed: edge.dashed,
    x1: round(first.x), y1: round(first.y), x2: round(last.x), y2: round(last.y),
    points: points.slice(1, -1).map((m) => ({ x: round(m.x), y: round(m.y) })), cx: lx, lx,
    ly: round((p.y + q.y) / 2 + 4), lw: Math.round(LABEL_CHAR * edge.label.length), loop: false };
}

/** The x a line may leave {@code box} from, by its top or its bottom: INSET off its corners; a waypoint's own. */
const span = (box) => (box.w > 2 * INSET ? [box.x + INSET, box.x + box.w - INSET] : [middle(box), middle(box)]);
const clamp = (v, [low, high]) => Math.max(low, Math.min(high, v));

/**
 * Where a line between {@code a} and {@code b}, of adjacent layers, leaves each: down the middle of the room they
 * share when one stands over the other, else from the point of each nearest the other. Lines into one box from
 * boxes and waypoints at different places so end apart.
 */
function ports(a, b) {
  const low = Math.max(span(a)[0], span(b)[0]);
  const high = Math.min(span(a)[1], span(b)[1]);
  if (low <= high) return [(low + high) / 2, (low + high) / 2];
  return [clamp(middle(b), span(a)), clamp(middle(a), span(b))];
}

/** The {@code k}-th of {@code n} lines between boxes of adjacent layers: from the upper's bottom to the lower's top. */
function layerLine(edge, a, b, k, n) {
  const shift = offset(k, n, Math.min(a.w, b.w));
  const [xa, xb] = ports(a, b);
  return polyline(edge, [{ x: clamp(xa + shift, span(a)), y: facing(a, b.y) },
    { x: clamp(xb + shift, span(b)), y: facing(b, a.y) }], 0);
}

/** The {@code k}-th of {@code n} lines between two boxes side by side in a layer: across the room between them. */
function sideLine(edge, a, b, k, n) {
  const y = a.y + a.h / 2 + offset(k, n, a.h);
  return polyline(edge, a.x < b.x ? [{ x: a.x + a.w, y }, { x: b.x, y }] : [{ x: a.x, y }, { x: b.x + b.w, y }], 0);
}

/** A line between two boxes of a layer with boxes between them: down from each, along lane {@code lane} under it. */
function detourLine(edge, a, b, lane) {
  const y = a.y + a.h + DETOUR + lane * PARALLEL;
  return polyline(edge, [{ x: middle(a), y: a.y + a.h }, { x: middle(a), y }, { x: middle(b), y },
    { x: middle(b), y: b.y + b.h }], 1);
}

/**
 * A line through the waypoints {@code passed}: from a's border to the near end of the first waypoint, along each
 * waypoint across its layer, from one to the next, and to b's border, every slanted piece between two layers, each
 * end where ports puts it. Its label is at the middle of the middle slanted piece, the one nearer b of two: a
 * subclass's extends next to its parent.
 */
function routedLine(edge, a, b, passed) {
  const points = [{ x: ports(a, passed[0])[0], y: facing(a, passed[0].y) }];
  let previous = a;
  passed.forEach((w, i) => {
    const next = passed[i + 1] || b;
    points.push({ x: w.x, y: facing(w, previous.y) }, { x: w.x, y: facing(w, next.y) });
    previous = w;
  });
  points.push({ x: ports(previous, b)[1], y: facing(b, previous.y) });
  return polyline(edge, points, 2 * Math.ceil(passed.length / 2));
}

/** The {@code k}-th loop of box {@code a}: right of it, PARALLEL further than the loop before, its label beside it. */
function loopLine(edge, a, k) {
  const cx = a.x + a.w + LOOP + k * PARALLEL;
  return { from: edge.from, to: edge.to, label: edge.label, arrow: edge.arrow, dashed: edge.dashed,
    x1: a.x + a.w, y1: round(a.y + a.h * 0.3), x2: a.x + a.w, y2: round(a.y + a.h * 0.7), points: [], cx,
    lx: cx + 4, ly: round(a.y + a.h / 2 + 4), lw: Math.round(LABEL_CHAR * edge.label.length), loop: true };
}

/** The room an edge's label takes: centred on (lx, ly), its baseline, or starting there for a loop's. */
function labelBox(e) {
  return { x: e.loop ? e.lx : e.lx - e.lw / 2, y: e.ly - 10, w: e.lw, h: LABEL_HEIGHT };
}

const overlaps = (a, b) => a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;

/**
 * Moves each label, in the graph's order, off the labels already placed and off the boxes: one line down, one up,
 * two down... three at most, and back at its place when none is free. A label never starts left of the drawing.
 */
function spreadLabels(edges, boxes) {
  const taken = roomGrid();
  boxes.forEach(taken.add);
  const placed = [];
  for (const e of edges) {
    if (!e.label) continue;
    if (labelBox(e).x < 2) e.lx = round(e.lx + 2 - labelBox(e).x);
    const base = e.ly;
    const free = [0, 1, -1, 2, -2, 3, -3].find((step) => {
      e.ly = round(base + step * LABEL_HEIGHT);
      const box = labelBox(e);
      return box.y >= 2 && !taken.hits(box);
    });
    if (free === undefined) e.ly = base;
    taken.add(labelBox(e));
    placed.push(labelBox(e));
  }
  return placed;
}

/** The rectangles already placed, by the cells of a 64 × 16 px grid they cover, so that a label meets only its neighbours. */
function roomGrid() {
  const cells = new Map();
  const keys = (r) => {
    const out = [];
    for (let gx = Math.floor(r.x / 64); gx <= Math.floor((r.x + r.w) / 64); gx++) {
      for (let gy = Math.floor(r.y / 16); gy <= Math.floor((r.y + r.h) / 16); gy++) out.push(gx + " " + gy);
    }
    return out;
  };
  return {
    add(r) {
      for (const k of keys(r)) (cells.get(k) || cells.set(k, []).get(k)).push(r);
    },
    hits(r) {
      return keys(r).some((k) => (cells.get(k) || []).some((o) => overlaps(r, o)));
    },
  };
}

/**
 * The line of each edge, in the graph's order, once the boxes are placed: a loop, a line through the waypoints
 * {@code via} gives it, a line between adjacent layers, one between boxes side by side ({@code before} tells), or a
 * detour under the layer of two boxes with boxes between them, the detours of a layer on three lanes in turn.
 */
function edgeLines(edges, index, boxes, via, before) {
  const between = new Map();          // the edges between the same two boxes, by the pair, in order
  const pairOf = (e) => {
    const a = index.get(e.from);
    const b = index.get(e.to);
    return Math.min(a, b) + " " + Math.max(a, b);
  };
  for (const e of edges) (between.get(pairOf(e)) || between.set(pairOf(e), []).get(pairOf(e))).push(e);
  const lanes = new Map();            // the next lane under each layer, by its top
  return edges.map((e) => {
    const a = boxes[index.get(e.from)];
    const b = boxes[index.get(e.to)];
    const same = between.get(pairOf(e));
    const k = same.indexOf(e);
    if (a === b) return loopLine(e, a, k);
    if (via.get(e).length) return routedLine(e, a, b, via.get(e));
    if (a.y !== b.y) return layerLine(e, a, b, k, same.length);
    if (Math.abs(before[index.get(e.from)] - before[index.get(e.to)]) === 1) return sideLine(e, a, b, k, same.length);
    const lane = lanes.get(a.y) || 0;
    lanes.set(a.y, lane + 1);
    return detourLine(e, a, b, lane % 3);
  });
}

/**
 * Where the boxes and lines of {@code graph} (readGraph's) go: {width, height, nodes: [{id, x, y, w, h, text, sub}],
 * edges: [{from, to, label, arrow, dashed, x1, y1, points: [{x, y}], x2, y2, cx, lx, ly, lw, loop}]}, both in the
 * graph's order: a line runs from (x1, y1) through its points to (x2, y2), (lx, ly) is the baseline of its label, lw
 * the label's width, and cx the reach of a loop. The same graph always gets the same layout. Each part of the graph,
 * the nodes linked to one another, is laid out in layers (see partLayers); a line between boxes more than one layer
 * apart passes a waypoint in each layer between them (link); the boxes and waypoints of each layer are ordered down,
 * up and down again by the positions of their neighbours and centred, and the parts are put side by side. No line
 * runs through a box: a line ends on the borders of its boxes, crosses a layer only at a waypoint, and runs between
 * two boxes of a layer only when they are side by side, else under the layer. Lines between the same two boxes run
 * PARALLEL apart; a self-edge is a loop right of its box, which keeps room for it. Labels move off one another and
 * off the boxes (spreadLabels), and the drawing grows to hold them. A box shows its label and kind cut to BOX_CHARS.
 */
export function graphLayout(graph) {
  const nodes = graph.nodes;
  const index = new Map(nodes.map((n, i) => [n.id, i]));
  const around = nodes.map(() => []);
  for (const e of graph.edges) {
    const a = index.get(e.from);
    const b = index.get(e.to);
    if (a !== b) {
      around[a].push([b, e]);
      around[b].push([a, e]);
    }
  }
  const boxes = nodes.map((n) => {
    const text = boxText(n.label);
    const sub = boxText(n.kind);
    return { id: n.id, x: 0, y: 0, w: Math.max(60, Math.round(16 + CHAR_WIDTH * Math.max(text.length, sub.length))),
      h: BOX_HEIGHT, text, sub };
  });
  const parts = graphParts(nodes.length, around).map((members) => partLayers(members, around, nodes));
  const where = [];                   // the layers of each node's part, and its layer there
  parts.forEach((layers) => layers.forEach((row, l) => row.forEach((v) => {
    where[v] = { layers, l };
  })));
  const slots = [...boxes];           // the boxes, then the waypoints
  const near = boxes.map(() => []);
  const via = new Map();              // the waypoints of each edge, by the edge
  for (const e of graph.edges) {
    const a = index.get(e.from);
    const b = index.get(e.to);
    if (a !== b) via.set(e, link(a, b, where, slots, near).map((w) => slots[w]));
  }
  const room = loopRooms(graph.edges, index, nodes.length);
  const before = new Array(nodes.length).fill(0);
  let left = MARGIN;
  let height = 0;
  for (const layers of parts) {
    sweep(layers, near, 1);
    sweep(layers, near, -1);
    sweep(layers, near, 1);
    left += placePart(layers, slots, room, before, left) + PART_GAP;
    height = Math.max(height, layers.length * BOX_HEIGHT + (layers.length - 1) * LAYER_GAP);
  }
  const edges = edgeLines(graph.edges, index, boxes, via, before);
  const labels = spreadLabels(edges, boxes);
  const right = Math.max(0, ...labels.map((b) => b.x + b.w + 8));
  const bottom = edges.reduce((most, e) => e.points.reduce((m, p) => Math.max(m, p.y + 8), most),
    Math.max(0, ...labels.map((b) => b.y + b.h + 8)));
  return { width: Math.ceil(Math.max(nodes.length ? left - PART_GAP + MARGIN : 2 * MARGIN, right)),
    height: Math.ceil(Math.max(height + 2 * MARGIN, bottom)), nodes: boxes, edges };
}
