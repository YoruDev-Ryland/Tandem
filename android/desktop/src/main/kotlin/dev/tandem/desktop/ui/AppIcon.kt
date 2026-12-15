package dev.tandem.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.unit.Density

/** The app icon (resources/tandem.svg, the Tandem mark) for a window's title bar and task switcher; null if unreadable. */
fun loadAppIcon(): Painter? = runCatching {
    WindowEnv::class.java.getResourceAsStream("/tandem.svg")!!.use { loadSvgPainter(it, Density(1f)) }
}.getOrNull()

@Composable
fun rememberAppIcon(): Painter? = remember { loadAppIcon() }
