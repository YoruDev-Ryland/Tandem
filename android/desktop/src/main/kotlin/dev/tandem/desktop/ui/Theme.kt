package dev.tandem.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

/**
 * The colour tokens of web/src/styles/tokens.css (the app's EmuColors), both themes. Names say what a colour means.
 * The focus row is inverted: [focusBg] is [ink], [focusInk] is [bg]. [wait] is amber (waiting), [fault] red (a
 * problem or a choice to make); neither is ever the only carrier of a state, the words are.
 */
@Immutable
data class TandemColors(
    val bg: Color,
    val ink: Color,
    val ink2: Color,
    val ink3: Color,
    val rule: Color,
    val rule2: Color,
    val focusBg: Color,
    val focusInk: Color,
    val wait: Color,
    val fault: Color,
    val raised: Color,
) {
    companion object {
        private val darkBg = Color(0xFF121212)
        private val darkInk = Color(0xFFF2F2F0)
        private val lightBg = Color(0xFFEDEDEA)
        private val lightInk = Color(0xFF141414)

        val Dark = TandemColors(
            bg = darkBg, ink = darkInk, ink2 = Color(0xFFA3A3A0), ink3 = Color(0xFF7E7E7B),
            rule = Color.White.copy(alpha = 0.07f), rule2 = Color.White.copy(alpha = 0.14f),
            focusBg = darkInk, focusInk = darkBg,
            wait = Color(0xFFF0A030), fault = Color(0xFFFF6B55), raised = Color(0xFF1C1C1B),
        )

        val Light = TandemColors(
            bg = lightBg, ink = lightInk, ink2 = Color(0xFF55554F), ink3 = Color(0xFF6B6B66),
            rule = Color.Black.copy(alpha = 0.09f), rule2 = Color.Black.copy(alpha = 0.18f),
            focusBg = lightInk, focusInk = lightBg,
            wait = Color(0xFF9A5C00), fault = Color(0xFFC23824), raised = Color(0xFFF8F7F3),
        )
    }
}

val LocalTandem = staticCompositionLocalOf { TandemColors.Dark }

/** The bundled OFL faces (resources/font, licences in resources/licenses). */
object TandemFonts {
    private fun bytes(name: String): ByteArray =
        TandemFonts::class.java.getResourceAsStream("/font/$name")?.use { it.readBytes() }
            ?: error("missing font resource $name")

    private fun face(name: String, weight: FontWeight, variation: FontVariation.Settings = FontVariation.Settings()) =
        Font(name, { bytes(name) }, weight, FontStyle.Normal, variation)

    val Barlow = FontFamily(
        face("barlow_regular.ttf", FontWeight.Normal),
        face("barlow_medium.ttf", FontWeight.Medium),
        face("barlow_semibold.ttf", FontWeight.SemiBold),
        face("barlow_bold.ttf", FontWeight.Bold),
    )

    val BarlowSemiCondensed = FontFamily(
        face("barlow_semi_condensed_semibold.ttf", FontWeight.SemiBold),
        face("barlow_semi_condensed_bold.ttf", FontWeight.Bold),
    )

    /** google/fonts ships JetBrains Mono only as a variable font; pin its weight axis to 400. */
    val JetBrainsMono = FontFamily(
        face("jetbrains_mono.ttf", FontWeight.Normal, FontVariation.Settings(FontVariation.weight(400))),
    )
}

/** The app's type roles (EmuType). Styles carry face, size and weight; colour comes from [LocalTandem]. */
object TandemType {
    val title = TextStyle(
        fontFamily = TandemFonts.BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 30.sp,
        letterSpacing = (-0.015).em, lineHeight = 31.sp,
    )
    /** The setup steps' question (26 in the setup mockup: the 420 px setup column). */
    val stepTitle = title.copy(fontSize = 26.sp, lineHeight = 29.sp)
    val section = TextStyle(fontFamily = TandemFonts.BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    /** Row actions and values ("Choose ↗", "On"). */
    val action = TextStyle(fontFamily = TandemFonts.BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    /** The bottom bar ("Settings", "Sync now"). */
    val bar = section
    val rowPrimary = TextStyle(fontFamily = TandemFonts.Barlow, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    val body = TextStyle(fontFamily = TandemFonts.Barlow, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 19.6.sp)
    val meta = TextStyle(fontFamily = TandemFonts.Barlow, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 18.sp)
    /** Clock and relative times, with tabular figures. */
    val time = meta.copy(fontFeatureSettings = "tnum")
    val mono = TextStyle(
        fontFamily = TandemFonts.JetBrainsMono, fontWeight = FontWeight.Normal, fontSize = 12.sp, fontFeatureSettings = "tnum",
    )
    /** The pairing code field. */
    val code = TextStyle(
        fontFamily = TandemFonts.JetBrainsMono, fontWeight = FontWeight.Normal, fontSize = 30.sp, letterSpacing = 0.18.em,
    )
}

@Composable
fun TandemTheme(dark: Boolean, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalTandem provides if (dark) TandemColors.Dark else TandemColors.Light, content = content)
}

// ---- following the system theme ----

/** Whether the desktop asks for dark. Behind an interface so tests and renders need no D-Bus. */
interface SystemTheme {
    fun isDark(): Boolean
    /** Calls [onChange] when the desktop switches; the result stops listening. */
    fun watch(onChange: (dark: Boolean) -> Unit): AutoCloseable = AutoCloseable {}
}

class FixedTheme(private val dark: Boolean) : SystemTheme {
    override fun isDark() = dark
}

/** The XDG settings portal's `org.freedesktop.appearance color-scheme`: 1 dark, 2 light; 0 (no preference) dark. */
fun colorSchemeIsDark(value: Any?): Boolean {
    var v = value
    while (v is Variant<*>) v = v.value
    val n = when (v) {
        is UInt32 -> v.toLong()
        is Number -> v.toLong()
        else -> return true
    }
    return n != 2L
}

@DBusInterfaceName("org.freedesktop.portal.Settings")
@Suppress("FunctionName")
interface PortalSettings : DBusInterface {
    /** Newer portals (version 2+). */
    fun ReadOne(namespace: String, key: String): Variant<*>
    /** Older portals: the value wrapped in one more variant. */
    fun Read(namespace: String, key: String): Variant<*>

    class SettingChanged(path: String, val namespace: String, val key: String, val value: Variant<*>) :
        DBusSignal(path, namespace, key, value)
}

/** [SystemTheme] from the XDG desktop portal over the session bus; no portal, or any failure: dark. */
class PortalTheme(private val log: (String) -> Unit = {}) : SystemTheme {
    private val ns = "org.freedesktop.appearance"
    private val key = "color-scheme"

    override fun isDark(): Boolean = try {
        DBusConnectionBuilder.forSessionBus().build().use { c -> colorSchemeIsDark(read(c)) }
    } catch (e: Exception) {
        log("theme: no settings portal (${e.javaClass.simpleName}); dark")
        true
    }

    private fun read(c: DBusConnection): Any? {
        val s = c.getRemoteObject(BUS, PATH, PortalSettings::class.java)
        return try { s.ReadOne(ns, key) } catch (e: Exception) { s.Read(ns, key) }
    }

    override fun watch(onChange: (dark: Boolean) -> Unit): AutoCloseable = try {
        val c = DBusConnectionBuilder.forSessionBus().build()
        c.addSigHandler(PortalSettings.SettingChanged::class.java) { s ->
            if (s.namespace == ns && s.key == key) onChange(colorSchemeIsDark(s.value))
        }
        AutoCloseable { runCatching { c.close() } }
    } catch (e: Exception) {
        AutoCloseable {}
    }

    private companion object {
        const val BUS = "org.freedesktop.portal.Desktop"
        const val PATH = "/org/freedesktop/portal/desktop"
    }
}
