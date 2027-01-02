package com.phoneuse.holo

/**
 * Self-contained, 100% offline **translucent frosted-glass** HTML5 HUD template (zero CDN deps).
 * Features crown clearance for the centered reactive Aether Core, ALL bullet points with smooth
 * scrolling, spectral theme sync (Amber / Cyan / Crimson), and Read/Stop narration controls.
 */
object HoloHudTemplate {
    fun escapeHtml(raw: String): String = buildString(raw.length + 16) {
        for (ch in raw) {
            when (ch) {
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '&' -> append("&amp;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun buildLessonDocument(lesson: VisualLesson, spectralPreset: Int = 1): String {
        val card = lesson.activeCard
        val badge = escapeHtml(card?.badge.orEmpty())
        val title = escapeHtml(card?.title ?: lesson.title)
        val subtitle = escapeHtml(card?.subtitle ?: lesson.subtitle)
        val emoji = escapeHtml(card?.emoji.orEmpty())
        val header = escapeHtml(lesson.title)
        val progress = "${lesson.activeIndex + 1} / ${lesson.cards.size}"
        return buildDocument(
            tag = "LUIMAS HOLO · $header",
            counter = progress,
            heroBadge = if (emoji.isNotEmpty()) "$emoji  $badge" else badge,
            title = title,
            bodyHtml = """<div class="sub">$subtitle</div>""",
            showNav = true,
            spectralPreset = spectralPreset,
        )
    }

    fun buildBriefDocument(
        title: String,
        subtitle: String,
        bullets: List<String>,
        sourceLabel: String = "",
        spectralPreset: Int = 1,
    ): String {
        // Show EVERY bullet point (no truncation!) inside a smoothly scrollable translucent glass panel.
        val items = bullets.joinToString("") { "<li>${escapeHtml(it)}</li>" }
        val tag = if (sourceLabel.isNotBlank()) "LUIMAS BRIEF · ${escapeHtml(sourceLabel)}" else "LUIMAS KNOWLEDGE HUD"
        val subLine = if (subtitle.isNotBlank()) """<div class="subline">${escapeHtml(subtitle)}</div>""" else ""
        return buildDocument(
            tag = tag,
            counter = "${bullets.size} pts",
            heroBadge = "",
            title = escapeHtml(title),
            bodyHtml = subLine + if (items.isNotEmpty()) "<ul>$items</ul>" else "<div class=\"sub\">No details available.</div>",
            showNav = false,
            spectralPreset = spectralPreset,
        )
    }

    fun buildDocument(
        tag: String,
        counter: String,
        heroBadge: String,
        title: String,
        bodyHtml: String,
        showNav: Boolean,
        spectralPreset: Int = 1,
    ): String {
        val (accent, accentRgb, glassRgba, subColor) = when (spectralPreset) {
            0 -> arrayOf("#FFBF2C", "255, 191, 44", "rgba(15, 9, 4, 0.54)", "#F2DFBD")
            2 -> arrayOf("#FA3359", "250, 51, 89", "rgba(20, 6, 12, 0.54)", "#F2CFD8")
            else -> arrayOf("#19D9ED", "25, 217, 237", "rgba(5, 14, 24, 0.52)", "#C5E8F5")
        }
        val badgeHtml = if (heroBadge.isNotBlank()) """<div class="badge">$heroBadge</div>""" else ""
        val nav = if (showNav) {
            """
            <div class="nav">
              <button onclick="if(window.HoloBridge)HoloBridge.step(-1)">◀ Prev</button>
              <button id="readBtn" class="speak" onclick="if(window.HoloBridge)HoloBridge.toggleSpeak()">🔊 Read</button>
              <button onclick="if(window.HoloBridge)HoloBridge.step(1)">Next ▶</button>
              <button class="close" onclick="if(window.HoloBridge)HoloBridge.dismiss()">Close</button>
            </div>
            """
        } else {
            """
            <div class="nav">
              <button id="readBtn" class="speak" onclick="if(window.HoloBridge)HoloBridge.toggleSpeak()">🔊 Read All</button>
              <button class="close" onclick="if(window.HoloBridge)HoloBridge.dismiss()">Close HUD</button>
            </div>
            """
        }
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no" />
<style>
  :root {
    --accent: $accent;
    --accent-rgb: $accentRgb;
    --glass: $glassRgba;
    --text: #F2FAFF;
    --sub: $subColor;
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: transparent !important;
    font-family: system-ui, -apple-system, sans-serif;
    color: var(--text);
    overflow: hidden;
  }
  /* Reserve crown space at the top-middle for the hovering reactive Aether Core WebView. */
  .shell {
    display: flex;
    flex-direction: column;
    max-height: calc(100vh - 54px);
    margin: 44px 12px 10px 12px;
    padding: 40px 14px 12px 14px;
    background: var(--glass);
    backdrop-filter: blur(12px);
    -webkit-backdrop-filter: blur(12px);
    border: 1px solid rgba(var(--accent-rgb), 0.62);
    border-radius: 18px;
    box-shadow: 0 8px 28px rgba(0, 0, 0, 0.38), 0 0 18px rgba(var(--accent-rgb), 0.16);
    overflow: hidden;
    transition: box-shadow 0.25s ease, border-color 0.25s ease;
  }
  .shell.speaking {
    border-color: rgba(var(--accent-rgb), 0.95);
    box-shadow: 0 8px 30px rgba(0, 0, 0, 0.42), 0 0 28px rgba(var(--accent-rgb), 0.38);
  }
  .head {
    flex-shrink: 0;
    display: flex; justify-content: space-between; align-items: center;
    font-size: 10.5px; letter-spacing: 0.9px; color: var(--accent);
    text-transform: uppercase;
    border-bottom: 1px solid rgba(var(--accent-rgb), 0.26);
    padding-bottom: 6px; margin-bottom: 8px;
  }
  .badge { flex-shrink: 0; font-size: 26px; font-weight: 700; color: var(--accent); margin-bottom: 4px; }
  .title { flex-shrink: 0; font-size: 18.5px; font-weight: 700; margin-bottom: 3px; color: var(--text); text-shadow: 0 1px 6px rgba(0,0,0,0.45); }
  .subline { font-size: 12.5px; font-weight: 600; color: var(--accent); margin-bottom: 7px; line-height: 1.35; }
  .body {
    flex: 1 1 auto;
    min-height: 0;
    overflow-y: auto;
    -webkit-overflow-scrolling: touch;
    padding-right: 4px;
  }
  .body::-webkit-scrollbar { width: 3px; }
  .body::-webkit-scrollbar-thumb { background: rgba(var(--accent-rgb), 0.45); border-radius: 3px; }
  .sub { font-size: 13.5px; color: var(--sub); line-height: 1.48; }
  ul { margin: 4px 0 4px 18px; padding: 0; font-size: 13px; color: var(--sub); line-height: 1.45; }
  li { margin-bottom: 6px; text-shadow: 0 1px 4px rgba(0,0,0,0.4); }
  .nav { flex-shrink: 0; display: flex; gap: 8px; margin-top: 10px; }
  button {
    flex: 1; padding: 9px 10px; border-radius: 11px;
    border: 1px solid rgba(var(--accent-rgb), 0.50);
    background: rgba(var(--accent-rgb), 0.16);
    color: var(--text); font-weight: 600; font-size: 12.5px;
    backdrop-filter: blur(6px);
  }
  button.speak.active {
    border-color: rgba(var(--accent-rgb), 0.95);
    background: rgba(var(--accent-rgb), 0.30);
  }
  button.close {
    border-color: rgba(255, 90, 120, 0.72);
    background: rgba(255, 90, 120, 0.22);
  }
</style>
</head>
<body>
  <div id="shell" class="shell">
    <div class="head"><span>${escapeHtml(tag)}</span><span>${escapeHtml(counter)}</span></div>
    $badgeHtml
    <div class="title">$title</div>
    <div class="body">$bodyHtml</div>
    $nav
  </div>
<script>
  window.HoloHud = {
    setSpeaking: function(on) {
      var s = document.getElementById('shell');
      var b = document.getElementById('readBtn');
      if (s) s.classList.toggle('speaking', !!on);
      if (b) {
        b.classList.toggle('active', !!on);
        b.textContent = on ? '⏹ Stop' : (${if (showNav) "'🔊 Read'" else "'🔊 Read All'"});
      }
    }
  };
</script>
</body>
</html>
        """.trimIndent()
    }
}
