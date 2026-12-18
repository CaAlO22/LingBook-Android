package com.lingji.desktop.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lingji.core.model.SubjectType
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

internal enum class Mark(val path: String) {
    Grip("M9 5h.5M9 12h.5M9 19h.5M15 5h.5M15 12h.5M15 19h.5"),
    Bell("M4 17L6 14V9A6 6 0 0 1 18 9V14L20 17ZM10 20Q12 23 14 20M12 2V3"),
    Library("M3 4v16M7 4v16M11 5v15M15 5l4 -1 3 15 -4 1z"),
    Book("M5 19V5Q5 3 7 3H19V21H7Q3 21 5 17H19M14 3V10L11.5 8 9 10V3"),
    Bits("M3 5Q3 3 5 3H10V10H3ZM14 14H21V19Q21 21 19 21H14ZM3 14H10V21H5Q3 21 3 19ZM17.5 2V10M13.5 6H21.5"),
    Todo("M20 11V18Q20 21 17 21H6Q3 21 3 18V7Q3 4 6 4H15M8 11L12 15 21 4"),
    Folder("M2 7Q2 5 4 5H9L11 7H20Q22 7 22 9V18Q22 20 20 20H4Q2 20 2 18ZM2 10H22"),
    Spark("M10 3Q11 11 19 12Q11 13 10 21Q9 13 1 12Q9 11 10 3ZM19 2V8M16 5H22"),
    Flow("M3 3H10V10H3ZM14 14H21V21H14ZM6 10V15Q6 18 9 18H14M10 6H15Q18 6 18 9V10"),
    Plus("M5 12H19M12 5V19"), Down("M6 9L12 15 18 9"), Next("M9 6L15 12 9 18"), Back("M10 5L3 12 10 19M3 12H21"),
    Search("M17 10A7 7 0 1 1 3 10A7 7 0 1 1 17 10M15 15L21 21"),
    Grid("M3 3H10V10H3ZM14 3H21V10H14ZM3 14H10V21H3ZM14 14H21V21H14Z"),
    List("M4 5H5M4 12H5M4 19H5M10 5H21M10 12H21M10 19H21"),
    More("M4 12H4.2M12 12H12.2M20 12H20.2"),
    Sort("M3 6H14M3 12H11M3 18H8M18 4V20L14 16M18 20L22 16"),
    Settings("M4 6H9M13 6H20M4 12H14M18 12H20M4 18H6M10 18H20M13 6A2 2 0 1 1 9 6A2 2 0 1 1 13 6M18 12A2 2 0 1 1 14 12A2 2 0 1 1 18 12M10 18A2 2 0 1 1 6 18A2 2 0 1 1 10 18"),
    Sync("M3 10A9 9 0 0 1 19 6L21 9M21 4V9H16M21 14A9 9 0 0 1 5 18L3 15M3 20V15H8"),
    Files("M7 21V4L3 8M7 4L11 8M17 3V20L13 16M17 20L21 16"),
    Panel("M3 4H21V20H3ZM10 4V20"), Close("M6 6L18 18M6 18L18 6"),
    Edit("M4 16L16 4Q17 3 18 4L20 6Q21 7 20 8L8 20L3 21ZM14 6L18 10"),
    Delete("M4 6H20M10 3H14M6 6L7 21H17L18 6M10 10V17M14 10V17"),
    Photo("M3 4H21V20H3ZM3 17L9 11 14 16 17 13 21 17M16 8H16.5"),
    Done("M4 12L10 18 20 6"), Save("M4 3H16L21 8V21H4ZM8 3V10H16V3M8 21V14H17V21"),
}

@Composable
internal fun Glyph(mark: Mark, color: Color = InkSoft, size: Int = 18) {
    val path = remember(mark) { PathParser().parsePathString(mark.path).toPath() }
    Canvas(Modifier.size(size.dp)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(if (mark == Mark.More || mark == Mark.Grip) 3.6f else 1.8f,
                cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

internal val SubjectType.label get() = when (this) {
    SubjectType.NOTEBOOK -> "笔记本"
    SubjectType.FRAGMENT -> "碎片"
    SubjectType.TODO -> "待办"
}
internal val SubjectType.mark get() = when (this) {
    SubjectType.NOTEBOOK -> Mark.Book
    SubjectType.FRAGMENT -> Mark.Bits
    SubjectType.TODO -> Mark.Todo
}
internal val SubjectType.tint get() = when (this) {
    SubjectType.NOTEBOOK -> Accent
    SubjectType.FRAGMENT -> Color(0xFF8860AB)
    SubjectType.TODO -> Color(0xFFB7772C)
}

@Composable
internal fun TileIcon(type: SubjectType, size: Int = 34) {
    Box(Modifier.size(size.dp).background(type.tint.copy(.11f), RoundedCornerShape((size / 3).dp)), Alignment.Center) {
        Glyph(type.mark, type.tint, size * 3 / 5)
    }
}

@Composable
internal fun Modifier.action(onClick: () -> Unit): Modifier =
    pointerHoverIcon(PointerIcon.Hand).clickable(onClick = onClick)

@Composable
internal fun DeskButton(text: String, icon: Mark? = null, primary: Boolean = false,
                        selected: Boolean = false, title: String = text, onClick: () -> Unit) {
    val color = if (primary) Color.White else if (selected) Accent else Ink
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val fill = when {
        primary -> if (hover) Color(0xFF096154) else Accent
        selected -> AccentSoft
        hover -> Outline.copy(.65f)
        else -> Color.Transparent
    }
    Row(Modifier.height(if (primary) 38.dp else 34.dp).clip(RoundedCornerShape(9.dp)).background(fill)
        .pointerHoverIcon(PointerIcon.Hand).semantics { contentDescription = title }
        .clickable(interactionSource = source, indication = null, onClick = onClick)
        .padding(horizontal = if (primary) 15.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (icon != null) Glyph(icon, if (primary || selected) color else InkSoft, 17)
        if (text.isNotEmpty()) Text(text, fontSize = 13.sp, color = color, maxLines = 1, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun Options(mark: Mark = Mark.More, title: String = "更多操作", label: String = "",
                     primary: Boolean = false, items: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        DeskButton(label, mark, primary, title = title) { open = true }
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            containerColor = CardWhite, shape = RoundedCornerShape(12.dp)) {
            items.forEach { (name, action) ->
                DropdownMenuItem(text = { Text(name, fontSize = 13.sp,
                    color = if (name.startsWith("删除") || name.startsWith("解散")) MaterialTheme.colorScheme.error else Ink) },
                    onClick = { open = false; action() }, modifier = Modifier.height(38.dp).widthIn(min = 152.dp))
            }
        }
    }
}

@Composable
internal fun Confirm(title: String, message: String, confirm: String, dismiss: () -> Unit, action: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, containerColor = CardWhite, title = { Text(title) },
        text = { Text(message) }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
        confirmButton = { Button(onClick = { action(); dismiss() }) { Text(confirm) } })
}

@Composable
internal fun TextPrompt(title: String, initial: String, dismiss: () -> Unit, multiline: Boolean = false, save: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    fun submit() { if (text.isNotBlank()) { save(text.trim()); dismiss() } }
    AlertDialog(onDismissRequest = dismiss, containerColor = CardWhite, title = { Text(title) },
        text = {
            OutlinedTextField(text, { text = it }, singleLine = !multiline, maxLines = if (multiline) 8 else 1,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent {
                    if (it.key == Key.Enter && (!multiline || it.isCtrlPressed) && it.type == KeyEventType.KeyDown) { submit(); true } else false
                })
            LaunchedEffect(Unit) { focus.requestFocus() }
        }, dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
        confirmButton = { Button(enabled = text.isNotBlank(), onClick = ::submit) { Text("确定") } })
}

/** 书页上的远山。图形随列宽裁切，无需外部图片。 */
@Composable
internal fun Hills(modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(0.dp))) {
        scale(size.width / 320f, size.height / 130f, Offset.Zero) {
            fun layer(path: String, color: Long) = drawPath(PathParser().parsePathString(path).toPath(), Color(color))
            drawCircle(Color(0xFFF2CB91), 19f, Offset(221f, 45f))
            layer("M0 87 Q30 60 51 69 T96 60 Q119 44 149 73 Q159 86 189 65 Q211 50 231 64 L270 39 Q290 28 320 44 V130H0Z", 0xFFE0E9DF)
            layer("M0 66 Q32 49 76 80 T142 84 Q178 58 206 77 T282 71 L320 57V130H0Z", 0xFFC4DCD0)
            layer("M0 82Q46 77 88 97 T190 100 Q244 68 270 82 T320 76V130H0Z", 0xFF9DC8B9)
            layer("M0 94 Q40 80 117 116 Q198 141 263 102 L320 80V130H0Z", 0xFF639F90)
            layer("M180 130 Q252 116 320 94 V130Z", 0xFF387E73)
            for ((x,y) in listOf(27 to 95, 39 to 99, 263 to 113, 276 to 109, 295 to 106, 304 to 100)) {
                val h = (x % 13 + 13).toFloat()
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(x.toFloat(), y - h); lineTo(x - h / 5, y.toFloat()); lineTo(x + h / 5, y.toFloat()); close()
                }
                drawPath(path, Color(0xFF347C6D))
            }
            drawPath(PathParser().parsePathString("M112 31Q118 31 121 36Q124 30 131 29M139 20Q144 20 146 24Q149 20 153 20M155 40Q160 40 163 44Q165 39 171 39").toPath(),
                Color(0xFF648B7F), style = Stroke(1.6f, cap = StrokeCap.Round))
        }
    }
}
