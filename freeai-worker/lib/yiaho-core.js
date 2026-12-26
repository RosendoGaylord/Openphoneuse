"use strict";

const path = require("path");
const fs = require("fs");

const ALLOWED_ORIGIN = "https://www.yiaho.com";
const DEFAULT_URL = `${ALLOWED_ORIGIN}/deepseek-gratuit-illimite/`;
const DEFAULT_MODELS_FILE = path.join(__dirname, "..", "models.json");
const DEFAULT_CHROMIUM_PATH =
  process.env.CHROMIUM_PATH ||
  "/data/data/com.termux/files/usr/bin/chromium-browser";

const INPUT_SEL =
  ".mwai-chatbot-container textarea[placeholder], .mwai-chatbot-container textarea";
const SUBMIT_SEL =
  '.mwai-chatbot-container button.mwai-input-submit, .mwai-chatbot-container button[aria-label*="Envoyer"], .mwai-chatbot-container button[aria-label*="Send"], .mwai-chatbot-container button[type="submit"]';

const ALIASES = {
  ds: "deepseek",
  "deepseek v4.1": "deepseek",
  "deepseek v4.1 flash": "deepseek",
  "deepseek-v4": "deepseek",
  "gpt-5": "gpt5",
  "gpt 5": "gpt5",
  chatgpt5: "gpt5",
  "chatgpt 5": "gpt5",
  "chatgpt-5": "gpt5",
  "gpt-6": "luna",
  gpt6: "luna",
  "gpt-6 luna": "luna",
  "gpt6 luna": "luna",
  "grok 4.20": "grok",
  "grok-4.20": "grok",
  grok4: "grok",
  dark: "dark-gpt",
  chatgpt: "chatgpt-gratuit",
  discussion: "ia-yiaho-discussion-libr",
};

function defaultModels() {
  return {
    deepseek: { label: "DeepSeek V4.1 Flash", url: DEFAULT_URL },
  };
}

/** Strictly restricts navigation URLs to the authorized https://www.yiaho.com origin. */
function isAllowedYiahoUrl(rawUrl) {
  if (typeof rawUrl !== "string" || !rawUrl.trim()) return false;
  try {
    const parsed = new URL(rawUrl);
    return parsed.protocol === "https:" && parsed.origin === ALLOWED_ORIGIN;
  } catch {
    return false;
  }
}

function loadModels(modelsFile = DEFAULT_MODELS_FILE) {
  try {
    if (fs.existsSync(modelsFile)) {
      const parsed = JSON.parse(fs.readFileSync(modelsFile, "utf8"));
      if (parsed && typeof parsed === "object") {
        const merged = { ...defaultModels(), ...parsed };
        for (const [k, v] of Object.entries(merged)) {
          if (!v || !isAllowedYiahoUrl(v.url)) {
            delete merged[k];
          }
        }
        return Object.keys(merged).length ? merged : defaultModels();
      }
    }
  } catch {
    // ignore corrupt cache and rebuild
  }
  return defaultModels();
}

function saveModels(models, modelsFile = DEFAULT_MODELS_FILE) {
  fs.writeFileSync(modelsFile, JSON.stringify(models, null, 2), "utf8");
}

function orderedKeys(models) {
  const priority = ["deepseek", "gpt5", "luna", "grok"];
  const all = Object.keys(models);
  const first = priority.filter((k) => all.includes(k));
  const rest = all.filter((k) => !priority.includes(k)).sort();
  return [...first, ...rest];
}

function slugify(str) {
  return String(str || "")
    .toLowerCase()
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-|-$/g, "")
    .slice(0, 24);
}

function resolveModelKey(rawInput, models) {
  const q = (rawInput || "").trim().toLowerCase();
  if (!q) return null;

  const keys = orderedKeys(models);
  if (/^\d+$/.test(q)) {
    const idx = parseInt(q, 10) - 1;
    return keys[idx] || null;
  }
  if (models[q]) return q;
  if (ALIASES[q] && models[ALIASES[q]]) return ALIASES[q];

  const compact = q.replace(/[\s_-]+/g, "");
  for (const k of keys) {
    if (k.replace(/[\s_-]+/g, "") === compact) return k;
    if ((models[k].label || "").toLowerCase().includes(q)) return k;
  }
  return null;
}

/**
 * Simple PID-based profile lock to prevent concurrent Chromium instances from corrupting
 * or locking the same userDataDir.
 */
function acquireProfileLock(profileDir) {
  fs.mkdirSync(profileDir, { recursive: true });
  const lockPath = path.join(profileDir, ".luimas-worker.lock");
  if (fs.existsSync(lockPath)) {
    try {
      const existing = JSON.parse(fs.readFileSync(lockPath, "utf8"));
      if (existing && typeof existing.pid === "number" && existing.pid !== process.pid) {
        try {
          process.kill(existing.pid, 0);
          const err = new Error(`Profile '${profileDir}' is already locked by PID ${existing.pid}`);
          err.code = "PROFILE_LOCKED";
          throw err;
        } catch (killErr) {
          if (killErr && killErr.code === "PROFILE_LOCKED") throw killErr;
          // Stale lock from dead PID — safe to overwrite.
        }
      }
    } catch (readErr) {
      if (readErr && readErr.code === "PROFILE_LOCKED") throw readErr;
    }
  }
  fs.writeFileSync(
    lockPath,
    JSON.stringify({ pid: process.pid, startedAt: new Date().toISOString() }),
    "utf8"
  );
  return () => {
    try {
      if (fs.existsSync(lockPath)) fs.unlinkSync(lockPath);
    } catch {
      // ignore cleanup error
    }
  };
}

/**
 * Launches Chromium via puppeteer-core using a caller-specified profile directory.
 * Note: Termux non-root Chromium requires `--no-sandbox` / `--disable-setuid-sandbox`;
 * no additional sandbox bypass flags are introduced here.
 */
async function launchSession(options = {}) {
  const puppeteer = options.puppeteer || require("puppeteer-core");
  const chromiumPath = options.chromiumPath || DEFAULT_CHROMIUM_PATH;
  const userDataDir = options.userDataDir || path.join(__dirname, "..", "chrome-profile");
  const useLock = options.useLock !== false;

  const releaseLock = useLock ? acquireProfileLock(userDataDir) : () => {};
  try {
    const browser = await puppeteer.launch({
      executablePath: chromiumPath,
      headless: true,
      userDataDir,
      args: [
        "--no-sandbox",
        "--disable-setuid-sandbox",
        "--disable-dev-shm-usage",
        "--disable-gpu",
      ],
    });
    const page = await browser.newPage();
    const cleanUa = (await browser.userAgent()).replace(/HeadlessChrome/g, "Chrome");
    await page.setUserAgent(cleanUa);
    await page.setViewport({ width: 1280, height: 800 });
    return { browser, page, releaseLock };
  } catch (err) {
    releaseLock();
    throw err;
  }
}

async function discoverModelsFromPage(page, existingModels = {}, modelsFile = DEFAULT_MODELS_FILE) {
  const rawLinks = await page.evaluate(() => {
    const out = [];
    const seen = new Set();

    function collect(anchors, inChatMenu) {
      for (const a of anchors) {
        const rawHref = a.getAttribute("href") || "";
        if (!rawHref || rawHref === "#" || rawHref.startsWith("javascript:")) continue;
        let url;
        try {
          url = new URL(rawHref, location.href).href;
        } catch {
          continue;
        }
        if (!url.startsWith("https://www.yiaho.com/")) continue;
        if (seen.has(url)) continue;
        const label = (a.textContent || "").replace(/\s+/g, " ").trim();
        if (!label) continue;
        seen.add(url);
        out.push({ label, url, inChatMenu });
      }
    }

    const chatBtns = Array.from(document.querySelectorAll('button[aria-label*="Chat IA"]'));
    for (const btn of chatBtns) {
      const li = btn.closest("li");
      if (li) collect(li.querySelectorAll("a[href]"), true);
    }

    collect(
      document.querySelectorAll(
        "#nv-primary-navigation-desktop-main a[href], #nv-primary-navigation-mobile-sidebar a[href]"
      ),
      false
    );

    return out;
  });

  const skipUrlRe =
    /\/(blog|forum|dictionnaire|mentions-legales|politique|faq|charte|contact|yiaho-plus|actualite)\b/i;
  const skipLabelRe = /yiaho\+|t[eé]l[eé]phone|phone|mobile app/i;

  const filtered = rawLinks.filter(
    (item) => isAllowedYiahoUrl(item.url) && !skipUrlRe.test(item.url) && !skipLabelRe.test(item.label)
  );

  const models = { ...defaultModels(), ...existingModels };
  const findBest = (labelRe, urlRe, excludeLabelRe = null) => {
    const hits = filtered.filter((item) => {
      if (excludeLabelRe && excludeLabelRe.test(item.label)) return false;
      return labelRe.test(item.label) || (urlRe && urlRe.test(item.url));
    });
    return hits.find((h) => h.inChatMenu) || hits[0] || null;
  };

  const ds = findBest(/deepseek/i, /deepseek/i);
  if (ds) models.deepseek = { label: ds.label, url: ds.url };
  const gpt5 = findBest(/chatgpt\s*5\b|gpt[\s-]*5\b/i, /chatgpt-?5|gpt-?5/i, /5\.1|luna|\b4\b|\bo1\b/i);
  if (gpt5) models.gpt5 = { label: gpt5.label, url: gpt5.url };
  const luna = findBest(/luna/i, /luna/i);
  if (luna) models.luna = { label: luna.label, url: luna.url };
  const grok = findBest(/grok/i, /grok/i);
  if (grok) models.grok = { label: grok.label, url: grok.url };

  const usedUrls = new Set(Object.values(models).map((m) => m.url));
  for (const item of filtered) {
    if (!item.inChatMenu || usedUrls.has(item.url)) continue;
    const cleanLabel = item.label.replace(/^[^\p{L}\p{N}]+/u, "").trim();
    const key = slugify(cleanLabel);
    if (!key || models[key]) continue;
    models[key] = { label: item.label, url: item.url };
    usedUrls.add(item.url);
  }

  saveModels(models, modelsFile);
  return models;
}

/**
 * Navigates to a validated Yiaho model route, detecting HTTP 429 rate limits and selector changes.
 * Does NOT bypass rate limits, CAPTCHAs, or access controls.
 */
async function gotoModel(page, url, options = {}) {
  if (!isAllowedYiahoUrl(url)) {
    const err = new Error(`Refusing navigation outside ${ALLOWED_ORIGIN}`);
    err.errorCode = "DISALLOWED_ORIGIN";
    err.retryable = false;
    throw err;
  }
  const navTimeoutMs = options.navTimeoutMs || 60000;
  const selectorTimeoutMs = options.selectorTimeoutMs || 25000;
  const maxRetries429 = typeof options.maxRetries429 === "number" ? options.maxRetries429 : 1;
  const backoffBaseMs = options.backoffBaseMs || 1500;
  const sleep = options.sleep || ((ms) => new Promise((r) => setTimeout(r, ms)));

  let attempt = 0;
  let total429 = 0;
  while (true) {
    attempt++;
    let count429 = 0;
    const onRes = (res) => {
      if (typeof res.status === "function" && res.status() === 429) count429++;
    };
    page.on("response", onRes);
    try {
      await page.goto(url, { waitUntil: "domcontentloaded", timeout: navTimeoutMs });
      await page.waitForSelector(INPUT_SEL, { timeout: selectorTimeoutMs });
    } catch (err) {
      total429 += count429;
      if (count429 > 0 && attempt <= maxRetries429) {
        await sleep(backoffBaseMs * attempt);
        continue;
      }
      const wrapped = new Error(
        count429 > 0
          ? `Rate limited (HTTP 429 x${total429}) while loading model page`
          : `Model selector unavailable (${err.message})`
      );
      wrapped.errorCode = count429 > 0 ? "RATE_LIMITED_429" : "SELECTOR_CHANGED_OR_TIMEOUT";
      wrapped.status = count429 > 0 ? 429 : 504;
      wrapped.retryable = count429 > 0;
      throw wrapped;
    } finally {
      page.off("response", onRes);
    }

    total429 += count429;
    const meta = await page.evaluate(() => {
      let aiName = "";
      let botId = "";
      const cfg = document.querySelector("script.mwai-config");
      if (cfg) {
        try {
          const parsed = JSON.parse(cfg.textContent);
          aiName = (parsed.params && parsed.params.aiName) || "";
          botId = (parsed.system && parsed.system.botId) || "";
        } catch {
          // ignore JSON error
        }
      }
      return { title: document.title || "", aiName, botId };
    });

    return { count429: total429, meta };
  }
}

async function getAiCount(page) {
  return page.evaluate(() => {
    const box = document.querySelector(".mwai-chatbot-container");
    if (!box) return 0;
    let els = box.querySelectorAll(".mwai-reply.mwai-ai .mwai-text");
    if (!els.length) els = box.querySelectorAll(".mwai-reply.mwai-ai");
    return els.length;
  });
}

async function submitPrompt(page, promptText) {
  await page.evaluate(
    (sel, text) => {
      const el = document.querySelector(sel);
      if (!el) throw new Error("Chat input textarea pawa jayni");
      el.focus();
      const setter = Object.getOwnPropertyDescriptor(
        window.HTMLTextAreaElement.prototype,
        "value"
      ).set;
      setter.call(el, "");
      el.dispatchEvent(new Event("input", { bubbles: true }));
      setter.call(el, text);
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
    },
    INPUT_SEL,
    promptText
  );

  await new Promise((r) => setTimeout(r, 180));

  const clicked = await page.evaluate((btnSel) => {
    const btn = document.querySelector(btnSel);
    if (btn && !btn.disabled) {
      btn.click();
      return true;
    }
    return false;
  }, SUBMIT_SEL);

  if (!clicked) {
    await page.keyboard.press("Enter");
  }
  return { clicked };
}

/** Strict check to ensure unrelated WordPress POST endpoints are ignored. */
function isRelevantMwaiEndpoint(url) {
  if (typeof url !== "string") return false;
  try {
    const parsed = new URL(url);
    if (parsed.origin !== ALLOWED_ORIGIN) return false;
    return /\/wp-json\/(?:mwai(?:-ui)?\/v\d+\/|.*\/(?:submit|chat|queries))/i.test(parsed.pathname);
  } catch {
    return false;
  }
}

/**
 * Registers a correlated response observer BEFORE submitting the prompt (fixes fast-response race!).
 * Returns `{ promise, cancel }`. Resolves with structured result:
 *   `{ ok: true, text, source, latencyMs, requestId }`
 *   or `{ ok: false, errorCode, message, status, retryable, latencyMs, requestId }`
 * Never returns error messages disguised as AI reply strings.
 */
function createReplyObserver(page, prevAiCount, options = {}) {
  const timeoutMs = options.timeoutMs || 90000;
  const pollIntervalMs = options.pollIntervalMs || 650;
  const stableChecksRequired = options.stableChecksRequired || 4;
  const requestId = options.requestId || "";
  const debug = Boolean(options.debug);
  const startedAt = Date.now();

  let done = false;
  let timer = null;
  let onResponse = null;
  let resolveFn = null;

  const finish = (payload) => {
    if (done) return;
    done = true;
    if (timer) clearTimeout(timer);
    if (onResponse) page.off("response", onResponse);
    resolveFn({ ...payload, requestId, latencyMs: Date.now() - startedAt });
  };

  const promise = new Promise((resolve) => {
    resolveFn = resolve;

    timer = setTimeout(() => {
      finish({
        ok: false,
        errorCode: "TIMEOUT",
        message: `No reply received within ${Math.round(timeoutMs / 1000)}s`,
        status: 504,
        retryable: true,
      });
    }, timeoutMs);

    onResponse = async (res) => {
      if (done) return;
      try {
        const req = res.request();
        if (!req || req.method() !== "POST") return;
        const u = res.url();
        // Reject unrelated WordPress POST responses (analytics, nonces, heartbeat, etc.).
        if (!isRelevantMwaiEndpoint(u)) return;

        const status = res.status();
        const ct = ((res.headers() && res.headers()["content-type"]) || "").toLowerCase();

        if (ct.includes("text/event-stream")) {
          if (debug) console.log(`[DEBUG] SSE POST ${status} ${u}`);
          return;
        }
        if (status === 429) {
          finish({
            ok: false,
            errorCode: "RATE_LIMITED_429",
            message: "Service returned HTTP 429 rate limit",
            status: 429,
            retryable: true,
          });
          return;
        }
        if (!ct.includes("json") && status < 400) return;

        const raw = await res.text();
        let json = null;
        try {
          json = JSON.parse(raw);
        } catch {
          // non-JSON response
        }

        const replyText =
          (json && typeof json.reply === "string" && json.reply) ||
          (json && json.data && typeof json.data.reply === "string" && json.data.reply) ||
          "";

        if (replyText.trim()) {
          finish({ ok: true, text: replyText.trim(), source: "network_json" });
          return;
        }
        if (status >= 400) {
          finish({
            ok: false,
            errorCode: status === 401 || status === 403 ? "SESSION_EXPIRED" : "SERVER_ERROR",
            message: (json && json.message) || raw.slice(0, 180) || `HTTP ${status}`,
            status,
            retryable: status >= 500,
          });
          return;
        }
        if (json && json.success === false && json.message) {
          finish({
            ok: false,
            errorCode: "API_ERROR",
            message: String(json.message),
            status: 502,
            retryable: false,
          });
        }
      } catch {
        // ignore aborted read errors
      }
    };

    page.on("response", onResponse);

    // Improved DOM fallback with streaming-indicator awareness.
    (async () => {
      let lastText = "";
      let stableChecks = 0;
      while (!done) {
        await new Promise((r) => setTimeout(r, pollIntervalMs));
        if (done) break;
        try {
          const snap = await page.evaluate(() => {
            const box = document.querySelector(".mwai-chatbot-container");
            if (!box) return { count: 0, text: "", streaming: false };
            const streaming = Boolean(
              box.querySelector(".mwai-reply.mwai-ai.mwai-loading, .mwai-loading, [aria-busy='true'], button.mwai-stop")
            );
            let els = box.querySelectorAll(".mwai-reply.mwai-ai .mwai-text");
            if (!els.length) els = box.querySelectorAll(".mwai-reply.mwai-ai");
            return {
              count: els.length,
              text: els.length ? (els[els.length - 1].innerText || "").trim() : "",
              streaming,
            };
          });

          if (snap.count > prevAiCount && snap.text.length > 0) {
            if (snap.streaming) {
              // Do not prematurely finalize while streaming indicator is still active.
              lastText = snap.text;
              stableChecks = 0;
              continue;
            }
            if (snap.text === lastText) {
              stableChecks++;
              if (stableChecks >= stableChecksRequired) {
                finish({ ok: true, text: snap.text, source: "dom_fallback" });
                return;
              }
            } else {
              lastText = snap.text;
              stableChecks = 0;
            }
          }
        } catch {
          // retry next tick
        }
      }
    })();
  });

  return {
    promise,
    cancel: (reason = "Cancelled by caller") => {
      finish({
        ok: false,
        errorCode: "CANCELLED",
        message: reason,
        status: 499,
        retryable: false,
      });
    },
  };
}

module.exports = {
  ALLOWED_ORIGIN,
  DEFAULT_URL,
  DEFAULT_MODELS_FILE,
  DEFAULT_CHROMIUM_PATH,
  INPUT_SEL,
  SUBMIT_SEL,
  ALIASES,
  defaultModels,
  isAllowedYiahoUrl,
  isRelevantMwaiEndpoint,
  loadModels,
  saveModels,
  orderedKeys,
  slugify,
  resolveModelKey,
  acquireProfileLock,
  launchSession,
  discoverModelsFromPage,
  gotoModel,
  getAiCount,
  submitPrompt,
  createReplyObserver,
};
