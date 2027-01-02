package com.phoneuse.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.today.TodayKind
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu

internal val todaySelectionColor: Color
    @Composable get() = pu.accent

@Composable
internal fun TodayHomeHeader(
    date: String,
    editing: Boolean,
    ready: Boolean,
    onEdit: () -> Unit,
    onAdd: () -> Unit,
    onShowVoice: (() -> Unit)? = null,
) {
    val c = pu
    var menu by remember { mutableStateOf(false) }
    val startEdit by rememberUpdatedState(onEdit)
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val hold = if (ready && !editing) Modifier.pointerInput(Unit) { detectTapGestures(onLongPress = { startEdit() }) } else Modifier
        Column(Modifier.weight(1f).then(hold), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(c.accent),
                )
                Text(
                    (if (editing) tr("DRAG TILE OR CORNER", "위젯이나 모서리를 끌어 보세요") else date).uppercase(),
                    style = MonoStyle,
                    fontSize = 11.sp,
                    letterSpacing = 1.1.sp,
                    color = c.accentText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                if (editing) tr("Edit Command Grid", "오늘 화면 편집") else tr("Command Center", "오늘 챙길 것"),
                fontSize = 24.sp,
                lineHeight = 30.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                color = c.text,
            )
        }
        if (!editing && onShowVoice != null) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.accentSoft)
                    .border(1.dp, c.accentBorder.copy(alpha = 0.72f), RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button, onClick = onShowVoice)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(c.accent))
                Text(
                    tr("Core", "코어"),
                    style = MonoStyle,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = c.accentText,
                )
            }
        }
        if (ready && !editing) {
            Box {
                IconBtn(
                    PuIcons.More,
                    tr("More options for Today", "오늘 화면 더보기"),
                    { menu = true },
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(c.surface.copy(alpha = if (c.dark) 0.72f else 0.9f))
                        .border(1.dp, c.accentBorder.copy(alpha = 0.36f), CircleShape)
                        .rotate(90f),
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = c.surface) {
                    DropdownMenuItem(text = { Text(tr("Edit layout", "배치 편집"), color = c.text) }, onClick = { menu = false; onEdit() })
                    DropdownMenuItem(text = { Text(tr("Add widget", "위젯 추가"), color = c.text) }, onClick = { menu = false; onAdd() })
                }
            }
        }
    }
}

@Composable
internal fun TodayEditorFooter(selected: TodayKind?, onRemove: (TodayKind) -> Unit, onAdd: () -> Unit, onDone: () -> Unit) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .background(c.surface.copy(alpha = if (c.dark) 0.9f else 0.98f))
            .border(1.dp, c.accentBorder.copy(alpha = 0.35f), RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected != null) {
            TextButton(onClick = { onRemove(selected) }) { Text(tr("Remove", "제거"), color = c.danger) }
        }
        PuButton(tr("Add widget", "위젯 추가"), onAdd, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
        PuButton(tr("Done", "완료"), onDone)
    }
}
