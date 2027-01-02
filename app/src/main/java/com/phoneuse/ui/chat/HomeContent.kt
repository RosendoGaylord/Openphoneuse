package com.phoneuse.ui.chat

import androidx.activity.compose.BackHandler
import com.phoneuse.i18n.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.chat.Conversation
import com.phoneuse.proactive.NudgeAction
import com.phoneuse.proactive.NudgeLog
import com.phoneuse.proactive.SentNudge
import com.phoneuse.today.TodayTile
import com.phoneuse.today.TodayKind
import com.phoneuse.today.TodayLayout
import com.phoneuse.ui.home.NudgeCards
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.delay
import java.time.ZoneId

/** A home quick action: tapping it puts [prompt] into the input. */
data class QuickAction(
    val label: String,
    val prompt: String,
    val icon: () -> ImageVector,
    val accent: Boolean = false,
    /** Board UnfoldedHome's one-row label. */
    val short: String = label,
)

val QUICK_ACTIONS get() = listOf(
    QuickAction(tr("Find nearby", "근처 찾기"), tr("Find a pharmacy that's open nearby", "근처에 문 연 약국 찾아줘"), { PuIcons.Pin }, accent = true, short = tr("Nearby", "근처")),
    QuickAction(tr("When to go?", "언제 나가?"), tr("Check traffic and tell me when I should leave for my next meeting", "다음 약속에 맞춰 언제 나가면 좋을지 교통 상황 확인해줘"), { PuIcons.Route }, short = tr("Directions", "길찾기")),
    QuickAction(tr("Find photos", "사진 찾기"), tr("Sort today's photos into folders by date", "오늘 찍은 사진 날짜별 폴더로 정리해줘"), { PuIcons.Photo }, short = tr("Photos", "사진")),
    QuickAction(tr("Sum up alerts", "알림 요약"), tr("Summarize my unread notifications", "안 읽은 알림 요약해줘"), { PuIcons.Lines }, short = tr("Alerts", "알림")),
    QuickAction(tr("Add event", "일정 넣기"), tr("Add a dentist appointment tomorrow at 3 PM", "내일 오후 3시 치과 일정 넣어줘"), { PuIcons.Calendar }, short = tr("Events", "일정")),
    QuickAction(tr("Tidy files", "파일 정리"), tr("Tidy up my Downloads folder", "다운로드 폴더 정리해줘"), { PuIcons.Folder }, short = tr("Files", "파일")),
)

/** From this width the home takes board UnfoldedHome's layout (the unfolded two-pane chat column). */
private val WIDE_HOME = 520.dp

/**
 * Futuristic Command Center Dashboard (`Today`): live telemetry strip, nudge cards,
 * draggable glass HUD widgets, quick command grid, and resume session card.
 */
@Composable
fun HomeContent(
    savedLayout: TodayLayout?,
    layoutReady: Boolean,
    onLayoutChange: (TodayLayout, (TodayLayout) -> TodayLayout) -> Unit,
    editing: Boolean,
    onEditingChange: (Boolean) -> Unit,
    latest: Conversation?,
    onQuickAction: (QuickAction) -> Unit,
    onContinue: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /** Live content for the tiles in the layout. Placed tiles can also display an empty state. */
    tiles: List<TodayTile> = emptyList(),
    tileActions: TodayTileActions = TodayTileActions(),
    /** The nudge log ("알아서 챙기기"); the pending, unexpired ones show as cards above the tiles. */
    nudgeLog: List<SentNudge> = emptyList(),
    onNudgeAction: (SentNudge, NudgeAction) -> Unit = { _, _ -> },
    onNudgeClose: (SentNudge) -> Unit = {},
    /** Switch cleanly back to the Aether Voice Core home stage. */
    onShowVoice: (() -> Unit)? = null,
    onOpenDigest: (() -> Unit)? = null,
    voiceActive: Boolean = false,
) {
    val c = pu
    val zone = remember { ZoneId.systemDefault() }
    var picker by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<TodayKind?>(null) }
    var revealKind by remember { mutableStateOf<TodayKind?>(null) }
    fun edit(kind: TodayKind?) {
        if (!layoutReady) return
        selected = kind
        onEditingChange(true)
    }
    fun done() {
        selected = null
        revealKind = null
        onEditingChange(false)
    }
    BackHandler(enabled = editing && !picker, onBack = ::done)
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(60_000L - value % 60_000L)
        }
    }
    BoxWithConstraints(modifier) {
        val wide = maxWidth >= WIDE_HOME
        val initial = remember(wide) { TodayLayout.default(wide) }
        val layout = savedLayout ?: initial
        val scroll = rememberScrollState()
        if (picker && layoutReady) {
            TodayWidgetPicker(layout, onDismiss = { picker = false }) { kind, width ->
                picker = false
                if (layout.slots.none { it.kind == kind }) {
                    onLayoutChange(initial) { current ->
                        if (current.slots.any { it.kind == kind }) current else current.put(kind, width)
                    }
                }
                edit(kind)
                revealKind = kind
            }
        }

        // Keep the same board and scroll container under the finger as a hold enters editing.
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f).fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (wide) 16.dp else 18.dp),
            ) content@{
                TodayHomeHeader(
                    date = homeDateLine(now, zone),
                    editing = editing,
                    ready = layoutReady,
                    onEdit = { edit(null) },
                    onAdd = { picker = true },
                    onShowVoice = onShowVoice,
                )

                if (!editing) {
                    TelemetryStrip(
                        tiles = tiles,
                        voiceActive = voiceActive,
                        onOpenVoice = onShowVoice,
                        onOpenDigest = onOpenDigest,
                    )
                }

                val nudges = remember(nudgeLog, now) { NudgeLog.active(nudgeLog, now) }
                if (nudges.isNotEmpty()) NudgeCards(nudges, now, onNudgeAction, onNudgeClose)

                if (layoutReady && layout.slots.isEmpty() && !editing) {
                    PuButton(tr("Add your first widget", "첫 위젯 추가"), { picker = true }, Modifier.fillMaxWidth())
                } else if (layoutReady) {
                    TodayWidgetBoard(
                        tiles = tiles, actions = tileActions, layout = layout, scrollState = scroll,
                        editing = editing, selected = selected,
                        onSelect = { selected = it }, onStartEditing = ::edit,
                        onPlace = { before, after ->
                            onLayoutChange(initial) { it.applyPlacement(before, after) }
                        },
                        revealKind = revealKind, onRevealed = { revealKind = null },
                    )
                }

                if (editing) return@content
                if (wide) {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (qa in QUICK_ACTIONS) QuickTile(qa, Modifier.weight(1f).fillMaxHeight(), label = qa.short) { onQuickAction(qa) }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                tr("QUICK COMMANDS", "바로 해보기"),
                                style = MonoStyle,
                                fontSize = 10.5.sp,
                                letterSpacing = 1.2.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = c.accentText,
                            )
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(1.dp)
                                    .background(
                                        Brush.horizontalGradient(
                                            listOf(c.accentBorder.copy(alpha = 0.65f), Color.Transparent),
                                        ),
                                    ),
                            )
                        }
                        for (row in QUICK_ACTIONS.chunked(3)) {
                            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (qa in row) QuickTile(qa, Modifier.weight(1f).fillMaxHeight()) { onQuickAction(qa) }
                            }
                        }
                    }
                }

                if (latest != null) {
                    val resumeShape = RoundedCornerShape(16.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(resumeShape)
                            .background(c.surface.copy(alpha = if (c.dark) 0.80f else 0.96f))
                            .border(1.dp, c.accentBorder.copy(alpha = if (c.dark) 0.36f else 0.45f), resumeShape)
                            .hudCornerTicks(c.accent.copy(alpha = 0.55f), lengthDp = 6f)
                            .clickable(role = Role.Button) { onContinue(latest.id) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(c.accent))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                tr("RESUME SESSION", "이어서 대화"),
                                style = MonoStyle,
                                fontSize = 9.5.sp,
                                letterSpacing = 1.0.sp,
                                color = c.accentText,
                            )
                            Text(
                                latest.title.ifBlank { tr("New chat", "새 대화") },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = c.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(relativeDay(latest.updatedAt, now, zone), style = MonoStyle, fontSize = 11.5.sp, color = c.textSub)
                        Icon(PuIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.accentText)
                    }
                }
            }
            if (editing && layoutReady) {
                TodayEditorFooter(
                    selected = selected,
                    onRemove = { kind ->
                        onLayoutChange(initial) { it.remove(kind) }
                        selected = null
                    },
                    onAdd = { picker = true },
                    onDone = ::done,
                )
            }
        }
    }
}

/** Compact futuristic telemetry strip giving live status even when widget tiles are empty. */
@Composable
private fun TelemetryStrip(
    tiles: List<TodayTile>,
    voiceActive: Boolean,
    onOpenVoice: (() -> Unit)?,
    onOpenDigest: (() -> Unit)?,
) {
    val c = pu
    val unread = tiles.filterIsInstance<TodayTile.Notifications>().firstOrNull()?.unread ?: 0
    val nextEvent = tiles.filterIsInstance<TodayTile.Events>().firstOrNull()?.items?.firstOrNull()?.time
    val nextAlarm = tiles.filterIsInstance<TodayTile.Alarm>().firstOrNull()?.time
    val nextSlot = nextEvent ?: nextAlarm ?: tr("CLEAR", "없음")
    val nextLabel = when {
        nextEvent != null -> tr("NEXT EVENT", "다음 일정")
        nextAlarm != null -> tr("ALARM", "알람")
        else -> tr("SCHEDULE", "일정")
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TelemetryChip(
            label = tr("VOICE", "음성"),
            value = if (voiceActive) tr("LIVE", "연결됨") else tr("READY", "대기"),
            active = voiceActive,
            modifier = Modifier.weight(1f),
            onClick = onOpenVoice,
        )
        TelemetryChip(
            label = tr("ALERTS", "알림"),
            value = if (unread > 0) "$unread" else tr("CLEAR", "없음"),
            active = unread > 0,
            modifier = Modifier.weight(1f),
            onClick = onOpenDigest,
        )
        TelemetryChip(
            label = nextLabel,
            value = nextSlot,
            active = nextEvent != null || nextAlarm != null,
            modifier = Modifier.weight(1f),
            onClick = null,
        )
    }
}

@Composable
private fun TelemetryChip(
    label: String,
    value: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)?,
) {
    val c = pu
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .clip(shape)
            .background(if (active) c.accentSoft.copy(alpha = if (c.dark) 0.72f else 0.9f) else c.surface.copy(alpha = if (c.dark) 0.72f else 0.92f))
            .border(1.dp, if (active) c.accentBorder.copy(alpha = 0.72f) else c.line.copy(alpha = 0.75f), shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            label,
            style = MonoStyle,
            fontSize = 9.5.sp,
            letterSpacing = 0.9.sp,
            color = if (active) c.accentText else c.textSub,
            maxLines = 1,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (active) c.accent else c.textSub.copy(alpha = 0.45f)),
            )
            Text(
                value,
                style = MonoStyle,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Sleek futuristic quick-command glass tile with glowing icon chip. */
@Composable
private fun QuickTile(qa: QuickAction, modifier: Modifier, label: String = qa.label, onClick: () -> Unit) {
    val c = pu
    val shape = RoundedCornerShape(18.dp)
    val glass = Brush.verticalGradient(
        listOf(
            (if (qa.accent) c.accentSoft else c.surface).copy(alpha = if (c.dark) 0.86f else 0.96f),
            c.sunken.copy(alpha = if (c.dark) 0.80f else 0.92f),
        ),
    )
    Column(
        modifier
            .heightIn(min = 84.dp)
            .clip(shape)
            .background(glass)
            .border(
                1.dp,
                if (qa.accent) c.accentBorder.copy(alpha = 0.72f) else c.accentBorder.copy(alpha = if (c.dark) 0.28f else 0.36f),
                shape,
            )
            .hudCornerTicks(c.accent.copy(alpha = if (qa.accent) 0.80f else 0.36f), lengthDp = 6f)
            .clickable(role = Role.Button, onClickLabel = tr("Put an example in the input", "입력창에 예시 넣기"), onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.accentSoft.copy(alpha = if (c.dark) 0.9f else 1f))
                .border(1.dp, c.accentBorder.copy(alpha = if (qa.accent) 0.75f else 0.4f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(qa.icon(), null, tint = if (qa.accent) c.accent else c.accentText, modifier = Modifier.size(16.dp))
        }
        Text(label, Modifier.padding(top = 6.dp), fontSize = 13.sp, fontWeight = FontWeight.Medium, color = c.text)
    }
}
