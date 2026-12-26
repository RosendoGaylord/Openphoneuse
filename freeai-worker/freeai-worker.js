"use strict";

const http = require("http");
const crypto = require("crypto");
const fs = require("fs");
const path = require("path");
const core = require("./lib/yiaho-core");

const DEFAULT_PORT = parseInt(process.env.FREEAI_PORT || "17841", 10);
const DEFAULT_HOST = "127.0.0.1"; // STRICTLY loopback only — never LAN/internet!
const MAX_BODY_BYTES = 128 * 1024;
const MAX_PROMPT_CHARS = 16 * 1024;
const TOKEN_FILE = path.join(__dirname, ".freeai-token");
const DEFAULT_WORKER_PROFILE = path.join(__dirname, "chrome-profile-worker");

function loadOrCreateToken(explicitToken) {
  if (explicitToken && explicitToken.length >= 16) return explicitToken;
  if (process.env.FREEAI_TOKEN && process.env.FREEAI_TOKEN.length >= 16) {
    return process.env.FREEAI_TOKEN;
  }
  try {
    if (fs.existsSync(TOKEN_FILE)) {
      const saved = fs.readFileSync(TOKEN_FILE, "utf8").trim();
      if (saved.length >= 16) return saved;
    }
  } catch {
    // regenerate below
  }
  const generated = crypto.randomBytes(32).toString("hex");
  fs.writeFileSync(TOKEN_FILE, generated + "\n", { encoding: "utf8", mode: 0o600 });
  return generated;
}

function constantTimeTokenMatch(provided, expected) {
  if (typeof provided !== "string" || typeof expected !== "string") return false;
  const a = Buffer.from(provided, "utf8");
  const b = Buffer.from(expected, "utf8");
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

function sendJson(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
  });
  res.end(body);
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let total = 0;
    const chunks = [];
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > MAX_BODY_BYTES) {
        req.destroy();
        const err = new Error("Request body exceeds 128 KB limit");
        err.status = 413;
        err.errorCode = "BODY_TOO_LARGE";
        reject(err);
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8").trim();
      if (!raw) return resolve({});
      try {
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          const err = new Error("JSON body must be an object");
          err.status = 400;
          err.errorCode = "INVALID_JSON";
          return reject(err);
        }
        resolve(parsed);
      } catch {
        const err = new Error("Malformed JSON body");
        err.status = 400;
        err.errorCode = "INVALID_JSON";
        reject(err);
      }
    });
    req.on("error", reject);
  });
}

/**
 * Creates a non-interactive authenticated loopback worker wrapping `lib/yiaho-core.js`.
 * Designed to be instantiated directly in Node unit tests with mocked `sessionLauncher`.
 *
 * Security guarantees:
 * - Binds strictly to 127.0.0.1 (loopback only).
 * - Requires Bearer token on every endpoint (including /health and /shutdown).
 * - No arbitrary shell execution, no arbitrary JS evaluation, no unrestricted URL navigation.
 * - Uses an isolated `chrome-profile-worker` + PID lockfile so the user's CLI profile stays untouched.
 * - Serializes prompts per conversation and deduplicates `request_id` to prevent response mixing.
 */
function createFreeAiWorker(options = {}) {
  const host = DEFAULT_HOST;
  const port = typeof options.port === "number" ? options.port : DEFAULT_PORT;
  const token = loadOrCreateToken(options.token);
  const models = options.models || core.loadModels(options.modelsFile);
  const workerProfile = options.userDataDir || DEFAULT_WORKER_PROFILE;
  const sessionLauncher = options.sessionLauncher || (() => core.launchSession({ userDataDir: workerProfile }));
  const gotoModelFn = options.gotoModel || core.gotoModel;
  const getAiCountFn = options.getAiCount || core.getAiCount;
  const submitPromptFn = options.submitPrompt || core.submitPrompt;
  const createObserverFn = options.createReplyObserver || core.createReplyObserver;
  const defaultTimeoutMs = options.defaultTimeoutMs || 60000;

  let session = null;
  let activeModelKey = options.initialModel || "deepseek";
  if (!models[activeModelKey]) activeModelKey = core.orderedKeys(models)[0];
  let currentUrl = "";
  let busy = false;
  let currentRequestId = null;
  let activeObserver = null;
  let lastError = null;
  let totalRequests = 0;
  let lastLatencyMs = 0;
  const seenRequestIds = new Set();
  const maxSeenIds = 256;

  function rememberRequestId(reqId) {
    seenRequestIds.add(reqId);
    if (seenRequestIds.size > maxSeenIds) {
      const oldest = seenRequestIds.values().next().value;
      seenRequestIds.delete(oldest);
    }
  }

  async function ensureSessionReady(modelKey) {
    const target = models[modelKey];
    if (!target || !core.isAllowedYiahoUrl(target.url)) {
      const err = new Error(`Model '${modelKey}' has missing or disallowed URL`);
      err.errorCode = "INVALID_MODEL";
      err.status = 400;
      throw err;
    }

    if (!session) {
      session = await sessionLauncher();
      currentUrl = "";
    }

    if (currentUrl !== target.url) {
      await gotoModelFn(session.page, target.url);
      currentUrl = target.url;
      activeModelKey = modelKey;
    }
  }

  async function closeSession() {
    if (activeObserver) {
      activeObserver.cancel("Worker shutting down");
      activeObserver = null;
    }
    if (session) {
      try {
        await session.browser.close();
      } catch {
        // ignore close error
      }
      if (typeof session.releaseLock === "function") session.releaseLock();
      session = null;
      currentUrl = "";
    }
  }

  function statusPayload() {
    return {
      ok: true,
      service: "luimas-freeai-worker",
      host,
      port: server.address() ? server.address().port : port,
      browserRunning: Boolean(session),
      busy,
      activeModel: activeModelKey,
      activeModelLabel: models[activeModelKey] ? models[activeModelKey].label : "",
      currentRequestId,
      totalRequests,
      lastLatencyMs,
      lastError,
    };
  }

  const server = http.createServer(async (req, res) => {
    const urlObj = new URL(req.url || "/", `http://${host}`);
    const pathname = urlObj.pathname;

    // Require Bearer token on ALL endpoints (never log the token!).
    const authHeader = req.headers.authorization || "";
    const provided = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
    if (!constantTimeTokenMatch(provided, token)) {
      return sendJson(res, 401, {
        ok: false,
        errorCode: "UNAUTHORIZED",
        message: "Missing or invalid Bearer token",
      });
    }

    try {
      if (req.method === "GET" && pathname === "/health") {
        return sendJson(res, 200, {
          ok: true,
          ready: true,
          browserRunning: Boolean(session),
          busy,
          activeModel: activeModelKey,
        });
      }

      if (req.method === "GET" && pathname === "/status") {
        return sendJson(res, 200, statusPayload());
      }

      if (req.method === "GET" && pathname === "/models") {
        const list = core.orderedKeys(models).map((key) => ({
          id: key,
          label: models[key].label,
          url: models[key].url,
          active: key === activeModelKey,
        }));
        return sendJson(res, 200, { ok: true, activeModel: activeModelKey, models: list });
      }

      if (req.method === "POST" && pathname === "/model") {
        const body = await readJsonBody(req);
        if (busy) {
          return sendJson(res, 409, { ok: false, errorCode: "WORKER_BUSY", message: "A request is currently in flight" });
        }
        const resolved = core.resolveModelKey(body.model || "", models);
        if (!resolved) {
          return sendJson(res, 400, { ok: false, errorCode: "UNKNOWN_MODEL", message: `Unknown model '${body.model || ""}'` });
        }
        if (session) {
          await ensureSessionReady(resolved);
        } else {
          activeModelKey = resolved;
        }
        return sendJson(res, 200, {
          ok: true,
          activeModel: activeModelKey,
          label: models[activeModelKey].label,
        });
      }

      if (req.method === "POST" && pathname === "/cancel") {
        const body = await readJsonBody(req);
        if (!activeObserver) {
          return sendJson(res, 200, { ok: true, cancelled: false, message: "No active request" });
        }
        if (body.request_id && currentRequestId && body.request_id !== currentRequestId) {
          return sendJson(res, 409, { ok: false, errorCode: "REQUEST_ID_MISMATCH", message: "Active request_id does not match" });
        }
        activeObserver.cancel(body.reason || "Cancelled via /cancel");
        return sendJson(res, 200, { ok: true, cancelled: true, request_id: currentRequestId });
      }

      if (req.method === "POST" && pathname === "/generate") {
        const body = await readJsonBody(req);
        const prompt = typeof body.prompt === "string" ? body.prompt.trim() : "";
        const requestId = typeof body.request_id === "string" && body.request_id.trim()
          ? body.request_id.trim()
          : `fai_${Date.now()}_${crypto.randomBytes(3).toString("hex")}`;
        const timeoutMs = typeof body.timeout_ms === "number"
          ? Math.max(2000, Math.min(180000, body.timeout_ms))
          : defaultTimeoutMs;
        const requestedModel = body.model ? core.resolveModelKey(body.model, models) : activeModelKey;

        if (!prompt || prompt.length > MAX_PROMPT_CHARS) {
          return sendJson(res, 400, {
            ok: false,
            errorCode: "INVALID_PROMPT",
            message: `prompt must be 1..${MAX_PROMPT_CHARS} chars`,
            request_id: requestId,
          });
        }
        if (!requestedModel) {
          return sendJson(res, 400, {
            ok: false,
            errorCode: "UNKNOWN_MODEL",
            message: `Unknown model '${body.model}'`,
            request_id: requestId,
          });
        }
        if (seenRequestIds.has(requestId)) {
          return sendJson(res, 409, {
            ok: false,
            errorCode: "DUPLICATE_REQUEST_ID",
            message: `Request '${requestId}' was already processed`,
            request_id: requestId,
          });
        }
        if (busy) {
          return sendJson(res, 409, {
            ok: false,
            errorCode: "WORKER_BUSY",
            message: "Worker is processing another prompt (serialized per conversation)",
            request_id: requestId,
          });
        }

        busy = true;
        currentRequestId = requestId;
        totalRequests++;
        rememberRequestId(requestId);
        const started = Date.now();
        try {
          await ensureSessionReady(requestedModel);
          const prevCount = await getAiCountFn(session.page);
          // Race-free: register response observer BEFORE submitting prompt!
          const observer = createObserverFn(session.page, prevCount, {
            timeoutMs,
            requestId,
          });
          activeObserver = observer;
          await submitPromptFn(session.page, prompt);
          const result = await observer.promise;
          lastLatencyMs = Date.now() - started;

          if (!result.ok) {
            lastError = { errorCode: result.errorCode, message: result.message, at: Date.now() };
            return sendJson(res, result.status || 502, {
              ok: false,
              request_id: requestId,
              model: activeModelKey,
              errorCode: result.errorCode,
              message: result.message,
              retryable: Boolean(result.retryable),
              latencyMs: lastLatencyMs,
            });
          }

          lastError = null;
          return sendJson(res, 200, {
            ok: true,
            request_id: requestId,
            model: activeModelKey,
            reply: result.text,
            source: result.source,
            latencyMs: lastLatencyMs,
          });
        } catch (err) {
          lastLatencyMs = Date.now() - started;
          const code = err.errorCode || "WORKER_ERROR";
          lastError = { errorCode: code, message: err.message, at: Date.now() };
          // Reset crashed browser session cleanly so next request can recover.
          if (/Target closed|Session closed|Protocol error|crashed/i.test(err.message || "")) {
            await closeSession();
          }
          return sendJson(res, err.status || 500, {
            ok: false,
            request_id: requestId,
            model: activeModelKey,
            errorCode: code,
            message: err.message || "Unexpected worker error",
            retryable: Boolean(err.retryable),
            latencyMs: lastLatencyMs,
          });
        } finally {
          activeObserver = null;
          currentRequestId = null;
          busy = false;
        }
      }

      if (req.method === "POST" && pathname === "/shutdown") {
        sendJson(res, 200, { ok: true, shuttingDown: true });
        setImmediate(async () => {
          await closeSession();
          server.close();
        });
        return;
      }

      return sendJson(res, 404, { ok: false, errorCode: "NOT_FOUND", message: `Unknown route ${req.method} ${pathname}` });
    } catch (err) {
      return sendJson(res, err.status || 500, {
        ok: false,
        errorCode: err.errorCode || "INTERNAL_ERROR",
        message: err.message || "Request failed",
      });
    }
  });

  return {
    server,
    token,
    start: () =>
      new Promise((resolve, reject) => {
        server.once("error", reject);
        server.listen(port, host, () => {
          server.removeListener("error", reject);
          resolve(server.address());
        });
      }),
    stop: async () => {
      await closeSession();
      await new Promise((resolve) => server.close(() => resolve()));
    },
  };
}

if (require.main === module) {
  const worker = createFreeAiWorker();
  worker
    .start()
    .then((addr) => {
      console.log(`FreeAi worker listening on http://${addr.address}:${addr.port} (loopback only)`);
      console.log(`Bearer token file (0600): ${TOKEN_FILE}`);
      console.log("Token value is intentionally NOT printed to logs.");
    })
    .catch((err) => {
      console.error("Failed to start FreeAi worker:", err.message);
      process.exit(1);
    });

  const handleSignal = async () => {
    await worker.stop();
    process.exit(0);
  };
  process.on("SIGINT", handleSignal);
  process.on("SIGTERM", handleSignal);
}

module.exports = { createFreeAiWorker, constantTimeTokenMatch, DEFAULT_HOST, DEFAULT_PORT };
