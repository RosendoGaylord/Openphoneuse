"use strict";

const readline = require("readline");
const path = require("path");
const core = require("./lib/yiaho-core");

function printMenu(models, activeKey = "") {
  const keys = core.orderedKeys(models);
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
  const keys = core.orderedKeys(models);
  console.log("\nAvailable Yiaho models:");
  keys.forEach((key, idx) => {
    const m = models[key];
    const mark = key === activeKey ? " [active]" : "";
    console.log(`  ${idx + 1}. ${key} — ${m.label}${mark}`);
    console.log(`     ${m.url}`);
  });
  console.log("");
}

async function pickModel(ask, models, activeKey = "") {
  const keys = core.orderedKeys(models);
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

    const key = core.resolveModelKey(trimmed, models);
    if (key) return { action: "select", key };

    console.log(`"${trimmed}" pawa jayni. 1-${keys.length} number ba naam dao.`);
  }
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

  let models = core.loadModels();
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

  let session = null;
  let closing = false;
  const userProfile = path.join(__dirname, "chrome-profile");

  const shutdown = async () => {
    if (closing) return;
    closing = true;
    try {
      rl.close();
    } catch {
      // ignore
    }
    if (session) {
      await session.browser.close().catch(() => {});
      session.releaseLock();
      session = null;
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
      console.log("Chromium launch hocche...");
      session = await core.launchSession({ userDataDir: userProfile });
      console.log("Yiaho menu scan hocche...");
      info = await core.gotoModel(session.page, core.DEFAULT_URL);
      currentUrl = core.DEFAULT_URL;
      if (info.count429 > 0) console.log(`Note: ${info.count429} ta 429 response esheche.`);
      models = await core.discoverModelsFromPage(session.page, models);
      if (listOnly) {
        printModelsDetailed(models);
        return;
      }
    }

    if (requestedRaw) {
      const matched = core.resolveModelKey(requestedRaw, models);
      if (!matched) {
        console.log(`Model pawa jayni: "${requestedRaw}"`);
        printModelsDetailed(models);
        return;
      }
      activeKey = matched;
    } else {
      while (!activeKey) {
        const choice = await pickModel(ask, models, "");
        if (choice.action === "exit") return;
        if (choice.action === "refresh") {
          if (!session) {
            console.log("Chromium launch hocche...");
            session = await core.launchSession({ userDataDir: userProfile });
            console.log("Yiaho menu refresh hocche...");
            info = await core.gotoModel(session.page, core.DEFAULT_URL);
            currentUrl = core.DEFAULT_URL;
          } else {
            console.log("Yiaho menu refresh hocche...");
          }
          models = await core.discoverModelsFromPage(session.page, models);
          continue;
        }
        activeKey = choice.key;
      }
    }

    if (!session) {
      console.log("Chromium launch hocche...");
      session = await core.launchSession({ userDataDir: userProfile });
    }

    if (currentUrl !== models[activeKey].url) {
      console.log(`${models[activeKey].label} khulche...`);
      info = await core.gotoModel(session.page, models[activeKey].url);
      currentUrl = models[activeKey].url;
      if (info.count429 > 0) console.log(`Note: ${info.count429} ta 429 response esheche.`);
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
        info = await core.gotoModel(session.page, models[nextKey].url);
        activeKey = nextKey;
        currentUrl = models[nextKey].url;
        if (info.count429 > 0) console.log(`Note: ${info.count429} ta 429 response esheche.`);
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
      if (lower === "exit" || lower === "quit" || lower === "*exit") break;
      if (lower === "*models" || lower === "/models") {
        printModelsDetailed(models, activeKey);
        continue;
      }
      if (lower === "*url" || lower === "/url") {
        console.log(`Active: ${activeKey} -> ${session.page.url()}\n`);
        continue;
      }
      if (lower === "*refresh" || lower === "/refresh") {
        models = await core.discoverModelsFromPage(session.page, models);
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
            models = await core.discoverModelsFromPage(session.page, models);
            console.log("List refresh hoye geche.");
            continue;
          }
          await switchToModel(choice.key);
          break;
        }
        if (shouldExit) break;
        continue;
      }
      if (lower.startsWith("*switch ") || lower.startsWith("/switch ") || lower.startsWith("/model ")) {
        const target = msg.split(/\s+/).slice(1).join(" ");
        const nextKey = core.resolveModelKey(target, models);
        if (!nextKey) {
          console.log(`Model pawa jayni: "${target}". Dekhte *switch likho.\n`);
          continue;
        }
        await switchToModel(nextKey);
        continue;
      }

      const prevCount = await core.getAiCount(session.page);
      // Race-free: register observer BEFORE submitting prompt.
      const observer = core.createReplyObserver(session.page, prevCount, {
        timeoutMs: 90000,
        debug,
      });
      await core.submitPrompt(session.page, msg);

      process.stdout.write(`${activeKey} vabche...`);
      const res = await observer.promise;
      process.stdout.write("\r" + " ".repeat(40) + "\r");
      if (res.ok) {
        console.log(`${activeKey}: ${res.text}\n`);
      } else {
        console.log(`${activeKey} [${res.errorCode}]: ${res.message}\n`);
      }
    }
  } finally {
    await shutdown();
  }
}

main().catch((err) => {
  console.error("Error:", err.message);
  process.exit(1);
});
