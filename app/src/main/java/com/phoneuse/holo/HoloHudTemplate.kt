package com.phoneuse.holo

/**
 * Self-contained, 100% offline transparent glassmorphic HTML5 HUD template (zero CDN deps).
 * Rendered over Android apps via `TYPE_ACCESSIBILITY_OVERLAY` in [JarvisHoloOverlayManager].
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

    fun buildLessonDocument(lesson: VisualLesson): String {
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
        )
    }

    fun buildBriefDocument(title: String, subtitle: String, bullets: List<String>, sourceLabel: String = ""): String {
        val items = bullets.take(5).joinToString("") { "<li>${escapeHtml(it)}</li>" }
        val tag = if (sourceLabel.isNotBlank()) "LUIMAS BRIEF · ${escapeHtml(sourceLabel)}" else "LUIMAS KNOWLEDGE HUD"
        val subLine = if (subtitle.isNotBlank()) """<div class="subline">${escapeHtml(subtitle.take(90))}</div>""" else ""
        return buildDocument(
            tag = tag,
            counter = "${bullets.size} pts",
            heroBadge = "",
            title = escapeHtml(title),
            bodyHtml = subLine + if (items.isNotEmpty()) "<ul>$items</ul>" else "<div class=\"sub\">No details available.</div>",
            showNav = false,
        )
    }

    fun buildDocument(
        tag: String,
        counter: String,
        heroBadge: String,
        title: String,
        bodyHtml: String,
        showNav: Boolean,
    ): String {
        val badgeHtml = if (heroBadge.isNotBlank()) """<div class="badge">$heroBadge</div>""" else ""
        val nav = if (showNav) {
            """
            <div class="nav">
              <button onclick="if(window.HoloBridge)HoloBridge.step(-1)">◀ Prev</button>
              <button onclick="if(window.HoloBridge)HoloBridge.step(1)">Next ▶</button>
              <button class="close" onclick="if(window.HoloBridge)HoloBridge.dismiss()">Close</button>
            </div>
            """
        } else {
            """
            <div class="nav">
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
    --cyan: #00F0FF;
    --amber: #FFAE00;
    --glass: rgba(5, 16, 28, 0.94);
    --text: #E9FFFF;
    --sub: #B7E4F0;
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: transparent !important;
    font-family: system-ui, -apple-system, sans-serif;
    color: var(--text);
    overflow: hidden;
  }
  .shell {
    display: flex;
    flex-direction: column;
    max-height: calc(100vh - 20px);
    margin: 10px 12px;
    padding: 12px 14px;
    background: var(--glass);
    border: 1px solid rgba(0, 240, 255, 0.72);
    border-radius: 16px;
    box-shadow: 0 4px 24px rgba(0, 0, 0, 0.55), 0 0 20px rgba(0, 240, 255, 0.22);
    overflow: hidden;
  }
  .head {
    flex-shrink: 0;
    display: flex; justify-content: space-between; align-items: center;
    font-size: 11px; letter-spacing: 0.8px; color: var(--amber);
    border-bottom: 1px solid rgba(0, 240, 255, 0.25);
    padding-bottom: 6px; margin-bottom: 8px;
  }
  .badge { flex-shrink: 0; font-size: 28px; font-weight: 700; color: var(--cyan); margin-bottom: 4px; }
  .title { flex-shrink: 0; font-size: 19px; font-weight: 600; margin-bottom: 4px; color: var(--text); }
  .subline { font-size: 13px; font-weight: 500; color: var(--cyan); margin-bottom: 6px; line-height: 1.35; }
  .body {
    flex: 1 1 auto;
    min-height: 0;
    overflow-y: auto;
    -webkit-overflow-scrolling: touch;
    padding-right: 2px;
  }
  .sub { font-size: 14px; color: var(--sub); line-height: 1.45; }
  ul { margin: 4px 0 0 18px; padding: 0; font-size: 13px; color: var(--sub); line-height: 1.42; }
  li { margin-bottom: 4px; }
  .nav { flex-shrink: 0; display: flex; gap: 8px; margin-top: 10px; }
  button {
    flex: 1; padding: 9px 10px; border-radius: 10px;
    border: 1px solid rgba(0, 240, 255, 0.55);
    background: rgba(0, 240, 255, 0.16);
    color: var(--text); font-weight: 600; font-size: 13px;
  }
  button.close { border-color: rgba(255, 90, 120, 0.72); background: rgba(255, 90, 120, 0.22); }
</style>
</head>
<body>
  <div class="shell">
    <div class="head"><span>${escapeHtml(tag)}</span><span>${escapeHtml(counter)}</span></div>
    $badgeHtml
    <div class="title">$title</div>
    <div class="body">$bodyHtml</div>
    $nav
  </div>
</body>
</html>
        """.trimIndent()
    }
}
