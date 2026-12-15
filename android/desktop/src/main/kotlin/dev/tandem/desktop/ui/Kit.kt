package dev.tandem.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// The window's grid (the mockups): the body is inset 26 px; rows carry 10 px of their own so the inverted focus row
// reaches 10 px past the text column, as `.item.focus { margin: 0 -10px; padding: 9px 10px }` does.
internal val BodyInset = 16.dp
internal val RowInset = 10.dp

/** The colours a row's content uses: the theme's, or all [TandemColors.focusInk] while it is the focus row. */
@Immutable
data class RowInk(val ink: Color, val ink2: Color, val ink3: Color, val wait: Color, val fault: Color) {
    companion object {
        fun of(c: TandemColors, focused: Boolean) =
            if (focused) RowInk(c.focusInk, c.focusInk, c.focusInk, c.focusInk, c.focusInk)
            else RowInk(c.ink, c.ink2, c.ink3, c.wait, c.fault)
    }
}

/**
 * Text in a role and colour. Barlow has no "↗", and the fallback a desktop picks is often a colour emoji, so the
 * arrow is set in JetBrains Mono, which has it.
 */
@Composable
internal fun T(
    text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE,
) {
    val s = style.copy(color = color)
    if ('↗' !in text) BasicText(text, modifier, s, overflow = TextOverflow.Ellipsis, maxLines = maxLines)
    else BasicText(withArrows(text), modifier, s, overflow = TextOverflow.Ellipsis, maxLines = maxLines)
}

internal fun withArrows(text: String): AnnotatedString = buildAnnotatedString {
    for (ch in text) {
        if (ch == '↗') withStyle(SpanStyle(fontFamily = TandemFonts.JetBrainsMono, fontWeight = FontWeight.Normal)) { append(ch) }
        else append(ch)
    }
}

@Composable
internal fun T(text: AnnotatedString, style: TextStyle, color: Color, modifier: Modifier = Modifier) =
    BasicText(text, modifier, style.copy(color = color))

/** Mouse click (which also takes the focus) and the semantic click, without a ripple. */
internal fun Modifier.activate(focus: FocusRequester?, enabled: Boolean, onActivate: () -> Unit): Modifier =
    if (!enabled) this else this
        .pointerInput(onActivate) { detectTapGestures { runCatching { focus?.requestFocus() }; onActivate() } }
        .semantics { role = Role.Button; onClick { onActivate(); true } }
        .onKeyEvent { e ->
            if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter || e.key == Key.Spacebar)) {
                onActivate(); true
            } else false
        }

/**
 * One row of a list: a rule above, 9 px padding, items on a baseline 12 px apart. With [onActivate] it takes the
 * focus and, while focused, is the inverted focus row; Enter (or a click) activates it.
 */
@Composable
internal fun ItemRow(
    onActivate: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    rule: Boolean = true,
    center: Boolean = false,
    content: @Composable RowScope.(RowInk) -> Unit,
) {
    val c = LocalTandem.current
    var focused by remember { mutableStateOf(false) }
    val fr = focus ?: remember { FocusRequester() }
    val ink = RowInk.of(c, focused)
    var m = modifier.fillMaxWidth()
    if (rule) m = m.drawBehind {
        val inset = RowInset.toPx()
        drawLine(c.rule, Offset(inset, 0f), Offset(size.width - inset, 0f), 1.dp.toPx())
    }
    if (onActivate != null) {
        m = m.focusRequester(fr).onFocusChanged { focused = it.isFocused }.activate(fr, true, onActivate).focusable()
    }
    if (focused) m = m.background(c.focusBg)
    Row(
        m.padding(horizontal = RowInset, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = if (center) Alignment.CenterVertically else Alignment.Top,
    ) { content(ink) }
}

@Composable
internal fun SectionHead(text: String, top: Dp = 22.dp) {
    val c = LocalTandem.current
    T(text, TandemType.section, c.ink2, Modifier.padding(start = RowInset, end = RowInset, top = top, bottom = 6.dp))
}

/** The 14 px box of a choice: outlined when off, filled when on. */
@Composable
internal fun CheckBox(on: Boolean, ink: RowInk) {
    val m = Modifier.size(14.dp)
    Box(if (on) m.background(ink.ink) else m.border(1.5.dp, ink.ink2))
}

/** A page: a scrolling body over a bottom bar. Arrows move the focus, Esc runs [onBack]. */
@Composable
internal fun Page(
    onBack: (() -> Unit)?,
    initialFocus: FocusRequester?,
    bar: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalTandem.current
    val fm = LocalFocusManager.current
    LaunchedEffect(initialFocus) { runCatching { initialFocus?.requestFocus() } }
    Column(
        Modifier.fillMaxSize().background(c.bg).onPreviewKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (e.key) {
                Key.DirectionDown -> { fm.moveFocus(FocusDirection.Down); true }
                Key.DirectionUp -> { fm.moveFocus(FocusDirection.Up); true }
                Key.Escape -> { onBack?.invoke(); onBack != null }
                else -> false
            }
        },
    ) {
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = BodyInset, end = BodyInset, top = 22.dp),
            content = body,
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 22.dp)
                .drawBehind { drawLine(c.rule2, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) }
                .padding(horizontal = BodyInset, vertical = 8.dp),
            // 22 px between labels: 2 here plus each item's own 10 px either side.
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = bar,
        )
    }
}

@Composable
internal fun RowScope.BarSpace() = Spacer(Modifier.weight(1f))

/**
 * A bottom-bar action in the bar style. [primary] is the inverted "Next"/"Finish" block, [dim] the quiet "Quit"/
 * "Back". While focused an item is inverted (the primary gets an outline). Left and Right move along the bar.
 */
@Composable
internal fun BarItem(
    text: String, onActivate: () -> Unit, primary: Boolean = false, dim: Boolean = false, focus: FocusRequester? = null,
) {
    val c = LocalTandem.current
    val fm = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val fr = focus ?: remember { FocusRequester() }
    val inverted = primary || focused
    var m = Modifier.focusRequester(fr).onFocusChanged { focused = it.isFocused }
        .onKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) false
            else when (e.key) {
                Key.DirectionLeft -> fm.moveFocus(FocusDirection.Left)
                Key.DirectionRight -> fm.moveFocus(FocusDirection.Right)
                else -> false
            }
        }
        .activate(fr, true, onActivate).focusable()
    if (primary && focused) m = m.border(1.5.dp, c.ink).padding(3.dp)
    if (inverted) m = m.background(c.focusBg)
    T(text, TandemType.bar, if (inverted) c.focusInk else if (dim) c.ink3 else c.ink, m.padding(horizontal = 10.dp, vertical = 4.dp))
}

/** A labelled single-line field with the mockup's underline (2 px ink while focused). Enter runs [onSubmit]. */
@Composable
internal fun Field(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    style: TextStyle = TandemType.rowPrimary,
    secret: Boolean = false,
    placeholder: String? = null,
) {
    val c = LocalTandem.current
    var focused by remember { mutableStateOf(false) }
    val fr = focus ?: remember { FocusRequester() }
    Column(modifier.padding(horizontal = RowInset).padding(top = 18.dp)) {
        T(label, TandemType.meta, c.ink2, Modifier.padding(bottom = 4.dp))
        Box(
            Modifier.fillMaxWidth().drawBehind {
                val w = (if (focused) 2.dp else 1.dp).toPx()
                drawLine(if (focused) c.ink else c.rule2, Offset(0f, size.height - w / 2), Offset(size.width, size.height - w / 2), w)
            }.padding(vertical = 6.dp),
        ) {
            if (value.isEmpty() && placeholder != null) T(placeholder, style, c.ink3)
            BasicTextField(
                value = value,
                onValueChange = onValue,
                singleLine = true,
                textStyle = style.copy(color = c.ink),
                cursorBrush = SolidColor(c.ink),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth().focusRequester(fr).onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) { onSubmit(); true } else false
                    },
            )
        }
    }
}

/** A line of copy in the body column. */
@Composable
internal fun Line(text: String, style: TextStyle, color: Color, top: Dp = 0.dp) =
    T(text, style, color, Modifier.padding(start = RowInset, end = RowInset, top = top))
