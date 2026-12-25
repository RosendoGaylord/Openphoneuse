const puppeteer = require("puppeteer-core");
const readline = require("readline");
const path = require("path");
const fs = require("fs");

const DEFAULT_URL = "https://www.yiaho.com/deepseek-gratuit-illimite/";
const MODELS_FILE = path.join(__dirname, "models.json");
const CHROMIUM_PATH =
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

function loadModels() {
  try {
    if (fs.existsSync(MODELS_FILE)) {
      const parsed = JSON.parse(fs.readFileSync(MODELS_FILE, "utf8"));
      if (parsed && typeof parsed === "object") {
        return { ...defaultModels(), ...parsed };
      }
    }
  } catch {
    // ignore corrupt cache and rebuild
  }
  return defaultModels();
}

function saveModels(models) {
  fs.writeFileSync(MODELS_FILE, JSON.stringify(models, null, 2), "utf8");
}

function orderedKeys(models) {
  const priority = ["deepseek", "gpt5", "luna", "grok"];
  const all = Object.keys(models);
  const first = priority.filter((k) => all.includes(k));
  const rest = all.filter((k) => !priority.includes(k)).sort();
  return [...first, ...rest];
}

function printMenu(models, activeKey = "") {
  const keys = orderedKeys(models);
  console.log(activeKey ? "\n=== Switch AI ===" : "\n=== FreeAi Models ===");
  keys.forEach((key, idx) => {
    const m = models[key];
    const mark = key === activeKey ? " [active]" : "";
    console.log(`  ${idx + 1}. ${m.label}${mark}`);
  });
  console.log(
    activeKey
      ? "  [r] Refresh list   [Enter] Cancel   [q] Exit\n"
      : "  [r] Refresh list   [q] Exit\n"
  );
}

function printModelsDetailed(models, activeKey = "") {
  const keys = orderedKeys(models);
  console.log("\nAvailable Yiaho models:");
  keys.forEach((key, idx) => {
    const m = models[key];
    const mark = key === activeKey ? " [active]" : "";
    console.log(`  ${idx + 1}. ${key} — ${m.label}${mark}`);
    console.log(`     ${m.url}`);
  });
  console.log("");
}

function slugify(str) {
  return str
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

async function pickModel(ask, models, activeKey = "") {
  const keys = orderedKeys(models);
  while (true) {
    printMenu(models, activeKey);
    const promptText = activeKey
      ? "Kon AI-ta use korbe? (number/name, Enter=cancel): "
      : "Kon AI-ta use korbe? (number/name): ";
    const raw = await ask(promptText);
    if (raw === null) return { action: "exit" };

    const trimmed = raw.trim();
    const lower = trimmed.toLowerCase();

    if (!trimmed) {
      if (activeKey) return { action: "cancel" };
      console.log(`1-${keys.length} number ba model-er naam likho.`);
      continue;
    }
    if (lower === "c" || lower === "cancel") {
      return { action: activeKey ? "cancel" : "exit" };
    }
    if (lower === "q" || lower === "exit" || lower === "quit") {
      return { action: "exit" };
    }
    if (lower === "r" || lower === "refresh") {
      return { action: "refresh" };
    }

    const key = resolveModelKey(trimmed, models);
    if (key) return { action: "select", key };

    console.log(`"${trimmed}" pawa jayni. 1-${keys.length} number ba naam dao.`);
  }
}

async function launchSession() {
  console.log("Chromium launch hocche...");
  const browser = await puppeteer.launch({
    executablePath: CHROMIUM_PATH,
    headless: true,
    userDataDir: path.join(__dirname, "chrome-profile"),
    args: [
      "--no-sandbox",
      "--disable-setuid-sandbox",
      "--disable-dev-shm-usage",
      "--disable-gpu",
    ],
  });
  const page = await browser.newPage();
  const cleanUa = (await browser.userAgent()).replace(
    /HeadlessChrome/g,
    "Chrome"
  );
  await page.setUserAgent(cleanUa);
  await page.setViewport({ width: 1280, height: 800 });
  return { browser, page };
}

async function discoverModelsFromPage(page, existingModels = {}) {
  const rawLinks = await page.evaluate(() => {
    const out = [];
    const seen = new Set();

    function collect(anchors, inChatMenu) {
      for (const a of anchors) {
        const rawHref = a.getAttribute("href") || "";
        if (!rawHref || rawHref === "#" || rawHref.startsWith("javascript:")) {
          continue;
        }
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

    const chatBtns = Array.from(
      document.querySelectorAll('button[aria-label*="Chat IA"]')
    );
    for (const btn of chatBtns) {
      const li = btn.closest("li");
      if (li) {
        collect(li.querySelectorAll("a[href]"), true);
      }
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
    (item) => !skipUrlRe.test(item.url) && !skipLabelRe.test(item.label)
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

  const gpt5 = findBest(
    /chatgpt\s*5\b|gpt[\s-]*5\b/i,
    /chatgpt-?5|gpt-?5/i,
    /5\.1|luna|\b4\b|\bo1\b/i
  );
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

  saveModels(models);
  return models;
}

async function gotoModel(page, url) {
  let count429 = 0;
  const onRes = (res) => {
    if (res.status() === 429) count429++;
  };
  page.on("response", onRes);
  try {
    await page.goto(url, { waitUntil: "domcontentloaded", timeout: 60000 });
    await page.waitForSelector(INPUT_SEL, { timeout: 25000 });
  } finally {
    page.off("response", onRes);
  }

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
    return { title: document.title, aiName, botId };
  });

  return { count429, meta };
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

function waitForReply(page, prevAiCount, timeoutMs = 90000, debug = false) {
  let done = false;
  let timer;
  let onResponse;

  return new Promise((resolve) => {
    const finish = (val) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (onResponse) page.off("response", onResponse);
      resolve(val);
    };

    timer = setTimeout(() => {
      finish("[Timeout: 90s-er moddhe reply pawa jayni]");
    }, timeoutMs);

    onResponse = async (res) => {
      try {
        const req = res.request();
        if (req.method() !== "POST") return;
        const u = res.url();
        if (!u.includes("/wp-json/")) return;

        const status = res.status();
        const ct = (res.headers()["content-type"] || "").toLowerCase();

        if (ct.includes("text/event-stream")) {
          if (debug) console.log(`\n[DEBUG] SSE POST ${status} ${u}\n`);
          return;
        }
        if (!ct.includes("json") && status < 400 && !debug) return;

        const raw = await res.text();
        if (debug) {
          console.log(
            `\n[DEBUG] POST ${status} ${u} (${ct})\n${raw.slice(0, 300)}\n`
          );
        }

        let json = null;
        try {
          json = JSON.parse(raw);
        } catch {
          // non-JSON response
        }

        const replyText =
          (json && typeof json.reply === "string" && json.reply) ||
          (json &&
            json.data &&
            typeof json.data.reply === "string" &&
            json.data.reply) ||
          "";

        if (replyText.trim()) {
          finish(replyText.trim());
          return;
        }
        if (status >= 400 && /mwai|chat/i.test(u)) {
          finish(
            `[Server error ${status}]: ${
              (json && json.message) || raw.slice(0, 180)
            }`
          );
          return;
        }
        if (
          json &&
          json.success === false &&
          json.message &&
          /mwai|chat/i.test(u)
        ) {
          finish(`[API error]: ${json.message}`);
        }
      } catch {
        // ignore aborted read errors
      }
    };

    page.on("response", onResponse);

    (async () => {
      let lastText = "";
      let stableChecks = 0;
      while (!done) {
        await new Promise((r) => setTimeout(r, 800));
        if (done) break;
        try {
          const snap = await page.evaluate(() => {
            const box = document.querySelector(".mwai-chatbot-container");
            if (!box) return { count: 0, text: "" };
            let els = box.querySelectorAll(".mwai-reply.mwai-ai .mwai-text");
            if (!els.length) els = box.querySelectorAll(".mwai-reply.mwai-ai");
            return {
              count: els.length,
              text: els.length
                ? (els[els.length - 1].innerText || "").trim()
                : "",
            };
          });

          if (snap.count > prevAiCount && snap.text.length > 0) {
            if (snap.text === lastText) {
              stableChecks++;
              if (stableChecks >= 3) {
                finish(snap.text);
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
}

async function main() {
  const args = process.argv.slice(2);
  const debug = args.includes("--debug");
  const listOnly = args.includes("--list");
  const refresh = args.includes("--refresh");
  const requestedRaw = args
    .filter((a) => !a.startsWith("--"))
    .join(" ")
    .trim();

  let models = loadModels();
  const hasCoreModels = Boolean(models.gpt5 && models.luna && models.grok);

  if (listOnly && hasCoreModels && !refresh) {
    printModelsDetailed(models);
    return;
  }

  const rl = readline.createInterface({
    input: process.stdin,
    output: process.stdout,
  });
  const ask = (q) =>
    new Promise((res) => {
      if (rl.closed) return res(null);
      const onClose = () => res(null);
      rl.once("close", onClose);
      rl.question(q, (ans) => {
        rl.removeListener("close", onClose);
        res(ans);
      });
    });

  let browser = null;
  let page = null;
  let closing = false;

  const shutdown = async () => {
    if (closing) return;
    closing = true;
    try {
      rl.close();
    } catch {
      // ignore
    }
    if (browser) {
      await browser.close().catch(() => {});
      browser = null;
    }
  };

  rl.on("SIGINT", async () => {
    console.log("\nBondho hocche...");
    await shutdown();
    process.exit(0);
  });

  try {
    const needScan = refresh || !hasCoreModels || listOnly;
    let activeKey = "";
    let currentUrl = "";
    let info = null;

    if (needScan) {
      ({ browser, page } = await launchSession());
      console.log("Yiaho menu scan hocche...");
      info = await gotoModel(page, DEFAULT_URL);
      currentUrl = DEFAULT_URL;
      if (info.count429 > 0) {
        console.log(`Note: ${info.count429} ta 429 response esheche.`);
      }
      models = await discoverModelsFromPage(page, models);

      if (listOnly) {
        printModelsDetailed(models);
        return;
      }
    }

    if (requestedRaw) {
      const matched = resolveModelKey(requestedRaw, models);
      if (!matched) {
        console.log(`Model pawa jayni: "${requestedRaw}"`);
        printModelsDetailed(models);
        return;
      }
      activeKey = matched;
    } else {
      while (!activeKey) {
        const choice = await pickModel(ask, models, "");
        if (choice.action === "exit") {
          return;
        }
        if (choice.action === "refresh") {
          if (!browser) {
            ({ browser, page } = await launchSession());
            console.log("Yiaho menu refresh hocche...");
            info = await gotoModel(page, DEFAULT_URL);
            currentUrl = DEFAULT_URL;
          } else {
            console.log("Yiaho menu refresh hocche...");
          }
          models = await discoverModelsFromPage(page, models);
          continue;
        }
        activeKey = choice.key;
      }
    }

    if (!browser) {
      ({ browser, page } = await launchSession());
    }

    if (currentUrl !== models[activeKey].url) {
      console.log(`${models[activeKey].label} khulche...`);
      info = await gotoModel(page, models[activeKey].url);
      currentUrl = models[activeKey].url;
      if (info.count429 > 0) {
        console.log(`Note: ${info.count429} ta 429 response esheche.`);
      }
    }

    const showConnected = (verb = "Ready! Connected") => {
      const name = (info && info.meta.aiName) || models[activeKey].label || activeKey;
      const bot = info && info.meta.botId ? ` (botId: ${info.meta.botId})` : "";
      console.log(`${verb}: ${name}${bot}`);
    };

    showConnected();
    console.log("Commands: *switch (AI change) | *models | *url | exit\n");

    const switchToModel = async (nextKey) => {
      if (nextKey === activeKey) {
        console.log(`Already ${models[activeKey].label}-ei acho.\n`);
        return;
      }
      console.log(`${models[nextKey].label}-e switch hocche...`);
      try {
        info = await gotoModel(page, models[nextKey].url);
        activeKey = nextKey;
        currentUrl = models[nextKey].url;
        if (info.count429 > 0) {
          console.log(`Note: ${info.count429} ta 429 response esheche.`);
        }
        showConnected("Switched! Connected");
        console.log("");
      } catch (err) {
        console.log(`Switch fail koreche (${err.message}).\n`);
      }
    };

    while (true) {
      const rawMsg = await ask("Apni: ");
      if (rawMsg === null) break;
      const msg = rawMsg.trim();
      if (!msg) continue;

      const lower = msg.toLowerCase();
      if (lower === "exit" || lower === "quit" || lower === "*exit") {
        break;
      }
      if (lower === "*models" || lower === "/models") {
        printModelsDetailed(models, activeKey);
        continue;
      }
      if (lower === "*url" || lower === "/url") {
        console.log(`Active: ${activeKey} -> ${page.url()}\n`);
        continue;
      }
      if (lower === "*refresh" || lower === "/refresh") {
        models = await discoverModelsFromPage(page, models);
        console.log("Model list refresh hoye geche.");
        printMenu(models, activeKey);
        continue;
      }
      if (lower === "*switch" || lower === "/switch") {
        let shouldExit = false;
        while (true) {
          const choice = await pickModel(ask, models, activeKey);
          if (choice.action === "cancel") {
            console.log(`Cancel. ${models[activeKey].label}-ei acho.\n`);
            break;
          }
          if (choice.action === "exit") {
            shouldExit = true;
            break;
          }
          if (choice.action === "refresh") {
            models = await discoverModelsFromPage(page, models);
            console.log("List refresh hoye geche.");
            continue;
          }
          await switchToModel(choice.key);
          break;
        }
        if (shouldExit) break;
        continue;
      }
      if (
        lower.startsWith("*switch ") ||
        lower.startsWith("/switch ") ||
        lower.startsWith("/model ")
      ) {
        const target = msg.split(/\s+/).slice(1).join(" ");
        const nextKey = resolveModelKey(target, models);
        if (!nextKey) {
          console.log(`Model pawa jayni: "${target}". Dekhte *switch likho.\n`);
          continue;
        }
        await switchToModel(nextKey);
        continue;
      }

      const prevCount = await getAiCount(page);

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
        msg
      );

      await new Promise((r) => setTimeout(r, 200));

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

      process.stdout.write(`${activeKey} vabche...`);
      const reply = await waitForReply(page, prevCount, 90000, debug);
      process.stdout.write("\r" + " ".repeat(40) + "\r");
      console.log(`${activeKey}: ${reply}\n`);
    }
  } finally {
    await shutdown();
  }
}

main().catch((err) => {
  console.error("Error:", err.message);
  process.exit(1);
});
