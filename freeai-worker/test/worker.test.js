"use strict";

const { describe, it } = require("node:test");
const assert = require("node:assert/strict");
const EventEmitter = require("node:events");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const http = require("node:http");

const core = require("../lib/yiaho-core");
const { createFreeAiWorker } = require("../freeai-worker");

function httpReq(port, method, urlPath, headers = {}, body = null) {
  return new Promise((resolve, reject) => {
    const payload = body ? JSON.stringify(body) : null;
    const req = http.request(
      {
        host: "127.0.0.1",
        port,
        method,
        path: urlPath,
        headers: {
          ...(payload ? { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(payload) } : {}),
          ...headers,
        },
      },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          const text = Buffer.concat(chunks).toString("utf8");
          try {
            resolve({ status: res.statusCode, json: JSON.parse(text), text });
          } catch {
            resolve({ status: res.statusCode, json: null, text });
          }
        });
      }
    );
    req.on("error", reject);
    if (payload) req.write(payload);
    req.end();
  });
}

class MockPage extends EventEmitter {
  constructor() {
    super();
    this.evalResult = { count: 0, text: "", streaming: false };
    this.navError = null;
  }
  async goto() {
    if (this.navError) throw this.navError;
  }
  async waitForSelector() {
    if (this.navError) throw this.navError;
  }
  async evaluate() {
    return this.evalResult;
  }
}

function makeMockResponse(url, status, jsonBody, contentType = "application/json") {
  return {
    url: () => url,
    status: () => status,
    headers: () => ({ "content-type": contentType }),
    request: () => ({ method: () => "POST" }),
    text: async () => (typeof jsonBody === "string" ? jsonBody : JSON.stringify(jsonBody)),
  };
}

describe("yiaho-core", () => {
  it("validates allowed origins strictly", () => {
    assert.equal(core.isAllowedYiahoUrl("https://www.yiaho.com/deepseek-gratuit-illimite/"), true);
    assert.equal(core.isAllowedYiahoUrl("http://www.yiaho.com/deepseek-gratuit-illimite/"), false);
    assert.equal(core.isAllowedYiahoUrl("https://evil.example.com/deepseek-gratuit-illimite/"), false);
    assert.equal(core.isAllowedYiahoUrl("javascript:alert(1)"), false);
    assert.equal(core.isAllowedYiahoUrl("file:///etc/passwd"), false);
  });

  it("filters unrelated WordPress POST endpoints", () => {
    assert.equal(core.isRelevantMwaiEndpoint("https://www.yiaho.com/wp-json/mwai-ui/v1/chats/submit"), true);
    assert.equal(core.isRelevantMwaiEndpoint("https://www.yiaho.com/wp-json/mwai/v1/simpleTextQuery"), true);
    assert.equal(core.isRelevantMwaiEndpoint("https://www.yiaho.com/wp-json/wp/v2/posts"), false);
    assert.equal(core.isRelevantMwaiEndpoint("https://other.com/wp-json/mwai-ui/v1/chats/submit"), false);
  });

  it("resolves model keys and aliases from actual models.json", () => {
    const models = core.loadModels();
    assert.equal(core.resolveModelKey("ds", models), "deepseek");
    assert.equal(core.resolveModelKey("GPT-5", models), "gpt5");
    assert.equal(core.resolveModelKey("gpt6 luna", models), "luna");
    assert.equal(core.resolveModelKey("grok 4.20", models), "grok");
    assert.equal(core.resolveModelKey("1", models), "deepseek");
    assert.equal(core.resolveModelKey("nonexistent-model", models), null);
  });

  it("rejects navigation to disallowed origins", async () => {
    const page = new MockPage();
    await assert.rejects(
      () => core.gotoModel(page, "https://example.org/"),
      (err) => err.errorCode === "DISALLOWED_ORIGIN"
    );
  });

  it("retries HTTP 429 with bounded backoff and returns structured error when exhausted", async () => {
    const page = new MockPage();
    let calls = 0;
    page.goto = async () => {
      calls++;
      page.emit("response", { status: () => 429 });
      throw new Error("429 Too Many Requests");
    };
    const sleeps = [];
    await assert.rejects(
      () =>
        core.gotoModel(page, core.DEFAULT_URL, {
          maxRetries429: 1,
          backoffBaseMs: 5,
          sleep: async (ms) => sleeps.push(ms),
        }),
      (err) => err.errorCode === "RATE_LIMITED_429" && err.status === 429
    );
    assert.equal(calls, 2);
    assert.deepEqual(sleeps, [5]);
  });

  it("observes fast response BEFORE submit and ignores unrelated WP POST", async () => {
    const page = new MockPage();
    const obs = core.createReplyObserver(page, 0, { timeoutMs: 2000, pollIntervalMs: 500, requestId: "r1" });

    // Unrelated WP endpoint with a `reply` field must be IGNORED!
    page.emit(
      "response",
      makeMockResponse("https://www.yiaho.com/wp-json/wp/v2/comments", 200, { reply: "WRONG_UNRELATED_REPLY" })
    );
    // Real MWAI endpoint arrives immediately
    page.emit(
      "response",
      makeMockResponse("https://www.yiaho.com/wp-json/mwai-ui/v1/chats/submit", 200, {
        reply: '{"protocol":"LUIMAS_V1","task_id":"r1","action":"noop","parameters":{}}',
      })
    );

    const res = await obs.promise;
    assert.equal(res.ok, true);
    assert.equal(res.source, "network_json");
    assert.equal(res.requestId, "r1");
    assert.match(res.text, /LUIMAS_V1/);
  });

  it("returns structured error on HTTP 429/500 instead of error strings", async () => {
    const page = new MockPage();
    const obs = core.createReplyObserver(page, 0, { timeoutMs: 2000, pollIntervalMs: 500, requestId: "r429" });
    page.emit(
      "response",
      makeMockResponse("https://www.yiaho.com/wp-json/mwai-ui/v1/chats/submit", 429, { message: "Slow down" })
    );
    const res = await obs.promise;
    assert.equal(res.ok, false);
    assert.equal(res.errorCode, "RATE_LIMITED_429");
    assert.equal(res.status, 429);
    assert.equal(res.retryable, true);
  });

  it("acquires and releases PID profile lock safely", () => {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "luimas-lock-"));
    try {
      const release = core.acquireProfileLock(tmp);
      assert.equal(fs.existsSync(path.join(tmp, ".luimas-worker.lock")), true);
      release();
      assert.equal(fs.existsSync(path.join(tmp, ".luimas-worker.lock")), false);
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });
});

describe("freeai-worker HTTP API", () => {
  it("enforces Bearer auth, serves health/models, correlates generate, blocks duplicate request_id, and supports cancel", async () => {
    const token = "test-secret-token-1234567890abcdef";
    const order = [];
    const mockPage = new MockPage();
    const worker = createFreeAiWorker({
      port: 0,
      token,
      sessionLauncher: async () => ({
        browser: { close: async () => {} },
        page: mockPage,
        releaseLock: () => {},
      }),
      gotoModel: async () => ({ count429: 0, meta: { aiName: "DeepSeek", botId: "b1" } }),
      getAiCount: async () => 0,
      createReplyObserver: (page, prev, opts) => {
        order.push("observer_registered");
        return core.createReplyObserver(page, prev, { ...opts, pollIntervalMs: 300 });
      },
      submitPrompt: async (page, prompt) => {
        order.push("prompt_submitted");
        if (prompt.includes("HANG")) return;
        page.emit(
          "response",
          makeMockResponse("https://www.yiaho.com/wp-json/mwai-ui/v1/chats/submit", 200, {
            reply: '{"protocol":"LUIMAS_V1","task_id":"req_1","action":"noop","parameters":{"reason":"ok"}}',
          })
        );
      },
    });

    const addr = await worker.start();
    const auth = { Authorization: `Bearer ${token}` };
    try {
      // 1. Unauthenticated rejected
      const unauth = await httpReq(addr.port, "GET", "/health");
      assert.equal(unauth.status, 401);
      assert.equal(unauth.json.errorCode, "UNAUTHORIZED");

      // 2. Authenticated health & models
      const health = await httpReq(addr.port, "GET", "/health", auth);
      assert.equal(health.status, 200);
      assert.equal(health.json.ok, true);

      const modelsRes = await httpReq(addr.port, "GET", "/models", auth);
      assert.equal(modelsRes.status, 200);
      assert.equal(modelsRes.json.models.length, 7);

      // 3. Generate verifies observer registered BEFORE submit
      const gen = await httpReq(addr.port, "POST", "/generate", auth, {
        request_id: "req_1",
        prompt: "Reply with LUIMAS_V1 JSON",
        model: "deepseek",
      });
      assert.equal(gen.status, 200);
      assert.equal(gen.json.ok, true);
      assert.equal(gen.json.request_id, "req_1");
      assert.deepEqual(order, ["observer_registered", "prompt_submitted"]);

      // 4. Duplicate request_id rejected with 409
      const dup = await httpReq(addr.port, "POST", "/generate", auth, {
        request_id: "req_1",
        prompt: "Repeat",
      });
      assert.equal(dup.status, 409);
      assert.equal(dup.json.errorCode, "DUPLICATE_REQUEST_ID");

      // 5. In-flight request cancellation
      const slowPromise = httpReq(addr.port, "POST", "/generate", auth, {
        request_id: "req_hang",
        prompt: "HANG please",
        timeout_ms: 10000,
      });
      await new Promise((r) => setTimeout(r, 80));
      const cancelRes = await httpReq(addr.port, "POST", "/cancel", auth, { request_id: "req_hang" });
      assert.equal(cancelRes.status, 200);
      assert.equal(cancelRes.json.cancelled, true);

      const slowDone = await slowPromise;
      assert.equal(slowDone.json.ok, false);
      assert.equal(slowDone.json.errorCode, "CANCELLED");

      // 6. Unknown route returns 404 (no shell/eval endpoints exist)
      const missing = await httpReq(addr.port, "POST", "/exec", auth, { cmd: "id" });
      assert.equal(missing.status, 404);
    } finally {
      await worker.stop();
    }
  });
});
