// private-coding-api: OpenAI-compatible proxy in front of Gemini and Groq, plus a small memory store (D1).
// Secrets (set in Cloudflare, never in this file): CLIENT_API_KEY, GEMINI_API_KEY, GROQ_API_KEY
// Bindings: DB (D1 database "companion-memory"), LIMITER (Workers Rate Limiting)
const GROQ_UPSTREAM = "https://api.groq.com/openai/v1";
const GEMINI_UPSTREAM = "https://generativelanguage.googleapis.com/v1beta/openai";
const GROQ_MODELS = new Set(["openai/gpt-oss-120b", "qwen/qwen3.8-27b"]);
const GEMINI_MODELS = new Set(["gemini-3.8-flash", "gemini-3.5-flash-lite"]);
// when the chosen provider is out of quota or down, the same request goes to the other provider
const FALLBACK_FOR_GEMINI = "openai/gpt-oss-120b";
const FALLBACK_FOR_GROQ = "gemini-3.5-flash-lite";
const MAX_COMPLETION_TOKENS = 32768;
const MAX_FACTS = 80;
const MAX_FACT_LEN = 200;

function json(data, status = 200, extra = {}) {
  return new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...extra } });
}

function cors(headers = {}) {
  return {
    ...headers,
    "access-control-allow-origin": "*",
    "access-control-allow-methods": "GET, POST, DELETE, OPTIONS",
    "access-control-allow-headers": "authorization, content-type",
    "access-control-expose-headers": "x-served-model, x-failover",
    "access-control-max-age": "86400"
  };
}

// shapes the request for the provider that will receive it
function prepare(payload, model, gemini) {
  const p = { ...payload, model };
  if (gemini) {
    delete p.store;
    delete p.reasoning_effort;
    delete p.reasoning_format;
    if (p.frequency_penalty !== undefined && p.frequency_penalty !== 0) delete p.frequency_penalty;
    if (p.presence_penalty !== undefined && p.presence_penalty !== 0) delete p.presence_penalty;
  } else {
    if (p.max_tokens !== undefined && p.max_completion_tokens === undefined) {
      p.max_completion_tokens = p.max_tokens;
      delete p.max_tokens;
    }
    if (model === "openai/gpt-oss-120b") {
      // reasoning tokens count against the limit: keep them small and leave room for the answer
      if (!p.reasoning_effort) p.reasoning_effort = "low";
      if (typeof p.max_completion_tokens !== "number" || p.max_completion_tokens < 2000) p.max_completion_tokens = 2000;
    }
  }
  if (typeof p.max_completion_tokens === "number" && Number.isFinite(p.max_completion_tokens)) {
    p.max_completion_tokens = Math.min(p.max_completion_tokens, MAX_COMPLETION_TOKENS);
  }
  return p;
}

async function callUpstream(model, payload, request, env) {
  const gemini = GEMINI_MODELS.has(model);
  const key = gemini ? env.GEMINI_API_KEY : env.GROQ_API_KEY;
  if (!key) return null;
  const headers = new Headers({ authorization: "Bearer " + key, "content-type": "application/json" });
  for (const name of ["accept", "x-request-id"]) {
    const value = request.headers.get(name);
    if (value) headers.set(name, value);
  }
  try {
    return await fetch((gemini ? GEMINI_UPSTREAM : GROQ_UPSTREAM) + "/chat/completions", {
      method: "POST",
      headers,
      body: JSON.stringify(prepare(payload, model, gemini)),
      signal: request.signal
    });
  } catch (e) {
    return null;
  }
}

function retryable(res) {
  return !res || res.status === 429 || res.status === 408 || res.status >= 500;
}

async function handleMemory(request, env, url) {
  if (!env.DB) return json({ error: { message: "Memory is not configured", type: "configuration_error" } }, 503, cors());
  const path = url.pathname;
  if (path === "/v1/memory" && request.method === "GET") {
    const r = await env.DB.prepare("SELECT id, text FROM facts ORDER BY id DESC LIMIT 60").all();
    return json({ facts: r.results || [] }, 200, cors());
  }
  if (path === "/v1/memory" && request.method === "POST") {
    let body;
    try { body = await request.json(); } catch (e) { return json({ error: { message: "Body must be JSON", type: "invalid_request_error" } }, 400, cors()); }
    const list = [];
    if (body && typeof body.text === "string") list.push(body.text);
    if (body && Array.isArray(body.facts)) for (const f of body.facts) if (typeof f === "string") list.push(f);
    const clean = list.map((t) => t.trim().slice(0, MAX_FACT_LEN)).filter((t) => t.length > 0).slice(0, 5);
    if (clean.length === 0) return json({ ok: true, added: 0 }, 200, cors());
    const now = Date.now();
    const stmts = clean.map((t) => env.DB.prepare("INSERT OR IGNORE INTO facts (text, created_at) VALUES (?, ?)").bind(t, now));
    stmts.push(env.DB.prepare("DELETE FROM facts WHERE id NOT IN (SELECT id FROM facts ORDER BY id DESC LIMIT " + MAX_FACTS + ")"));
    await env.DB.batch(stmts);
    return json({ ok: true, added: clean.length }, 200, cors());
  }
  if (path === "/v1/memory" && request.method === "DELETE") {
    await env.DB.prepare("DELETE FROM facts").run();
    return json({ ok: true }, 200, cors());
  }
  if (path.startsWith("/v1/memory/") && request.method === "DELETE") {
    const id = parseInt(path.slice("/v1/memory/".length), 10);
    if (!Number.isFinite(id)) return json({ error: { message: "Bad id", type: "invalid_request_error" } }, 400, cors());
    await env.DB.prepare("DELETE FROM facts WHERE id = ?").bind(id).run();
    return json({ ok: true }, 200, cors());
  }
  return json({ error: { message: "Not found", type: "invalid_request_error" } }, 404, cors());
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: cors() });
    if (url.pathname === "/" || url.pathname === "/health") {
      return json({
        ok: true,
        service: "private-coding-api",
        provider: "multi",
        providers: { gemini: Boolean(env.GEMINI_API_KEY), groq: Boolean(env.GROQ_API_KEY) },
        configured: Boolean(env.GEMINI_API_KEY || env.GROQ_API_KEY),
        failover: true,
        memory: Boolean(env.DB),
        rateLimit: Boolean(env.LIMITER)
      }, 200, cors());
    }

    // a limit per caller address, checked before anything else so wrong keys cannot be brute-forced either
    if (env.LIMITER) {
      const ip = request.headers.get("cf-connecting-ip") || "unknown";
      const verdict = await env.LIMITER.limit({ key: ip });
      if (!verdict.success) {
        return json({ error: { message: "Too many requests, slow down", type: "rate_limit_error" } }, 429, cors({ "retry-after": "10" }));
      }
    }

    if (!env.CLIENT_API_KEY || request.headers.get("authorization") !== "Bearer " + env.CLIENT_API_KEY) {
      return json({ error: { message: "Unauthorized", type: "authentication_error" } }, 401, cors());
    }

    if (url.pathname === "/v1/models" && request.method === "GET") {
      const data = [];
      if (env.GEMINI_API_KEY) for (const id of GEMINI_MODELS) data.push({ id, object: "model", created: 0, owned_by: "google" });
      if (env.GROQ_API_KEY) for (const id of GROQ_MODELS) data.push({ id, object: "model", created: 0, owned_by: "groq" });
      return json({ object: "list", data }, 200, cors());
    }

    if (url.pathname === "/v1/memory" || url.pathname.startsWith("/v1/memory/")) {
      return handleMemory(request, env, url);
    }

    if (url.pathname !== "/v1/chat/completions" || request.method !== "POST") {
      return json({ error: { message: "Not found", type: "invalid_request_error" } }, 404, cors());
    }
    let payload;
    try { payload = await request.json(); }
    catch (e) { return json({ error: { message: "Request body must be valid JSON", type: "invalid_request_error" } }, 400, cors()); }
    if (!payload || typeof payload !== "object" || typeof payload.model !== "string") {
      return json({ error: { message: "A valid model is required", type: "invalid_request_error" } }, 400, cors());
    }
    const model = payload.model;
    if (!GEMINI_MODELS.has(model) && !GROQ_MODELS.has(model)) {
      return json({ error: { message: "Unsupported model. Allowed: " + [...GEMINI_MODELS, ...GROQ_MODELS].join(", "), type: "invalid_request_error" } }, 400, cors());
    }

    let res = await callUpstream(model, payload, request, env);
    let served = model;
    let failover = false;
    if (retryable(res)) {
      const alt = GEMINI_MODELS.has(model) ? FALLBACK_FOR_GEMINI : FALLBACK_FOR_GROQ;
      const res2 = alt !== model ? await callUpstream(alt, payload, request, env) : null;
      if (res2 && (!res || !retryable(res2))) {
        if (res && res.body) res.body.cancel();
        res = res2;
        served = alt;
        failover = true;
      }
    }
    if (!res) {
      return json({ error: { message: "No model provider is available right now", type: "upstream_error" } }, 502, cors());
    }
    const out = new Headers(cors({ "content-type": res.headers.get("content-type") || "application/json", "cache-control": "no-store", "x-served-model": served, "x-failover": failover ? "1" : "0" }));
    for (const name of ["retry-after", "x-ratelimit-limit-requests", "x-ratelimit-remaining-requests", "x-ratelimit-reset-requests", "x-ratelimit-limit-tokens", "x-ratelimit-remaining-tokens", "x-ratelimit-reset-tokens"]) {
      const value = res.headers.get(name);
      if (value) out.set(name, value);
    }
    return new Response(res.body, { status: res.status, headers: out });
  }
};
