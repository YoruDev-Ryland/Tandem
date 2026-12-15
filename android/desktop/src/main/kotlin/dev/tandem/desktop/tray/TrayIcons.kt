package dev.tandem.desktop.tray

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The tray mark: two blocks side by side, for two devices in step (the mockup's "Tray icon states"). The states
 * differ by fill as well as colour: synced = both filled ink; waiting = left ink, right amber; needs you or a problem
 * = left outlined, right red; paused or signed out = both outlined grey.
 */
enum class TrayIcon { Synced, Waiting, Fault, Off }

/** The mark's colours (ARGB), the app's tokens. Dark is the mockup's; light is for a light panel. */
data class IconPalette(val ink: Int, val ink2: Int, val ink3: Int, val wait: Int, val fault: Int) {
    companion object {
        val Dark = IconPalette(
            ink = 0xFFF2F2F0.toInt(), ink2 = 0xFFA3A3A0.toInt(), ink3 = 0xFF7E7E7B.toInt(),
            wait = 0xFFF0A030.toInt(), fault = 0xFFFF6B55.toInt(),
        )
        val Light = IconPalette(
            ink = 0xFF141414.toInt(), ink2 = 0xFF55554F.toInt(), ink3 = 0xFF6B6B66.toInt(),
            wait = 0xFF9A5C00.toInt(), fault = 0xFFC23824.toInt(),
        )
    }
}

/** The pixmap sizes the tray is given; the host picks the nearest. */
val ICON_SIZES = listOf(22, 32, 48)

/** One square icon: [argb] is ARGB32 in network byte order (the StatusNotifierItem IconPixmap format). */
class IconPixmap(val size: Int, val argb: ByteArray)

/**
 * Where the blocks sit at [size] px: the mockup's 18-unit drawing (blocks 6×10, 2 apart, outline 1.6), scaled and
 * snapped to whole pixels, centred so the mark stays crisp.
 */
data class BlockGeometry(val leftX: Int, val rightX: Int, val y: Int, val width: Int, val height: Int, val stroke: Int)

fun blockGeometry(size: Int): BlockGeometry {
    val s = size / 18f
    val w = (6 * s).roundToInt()
    var gap = (2 * s).roundToInt()
    if ((size - 2 * w - gap) % 2 != 0) gap++
    var h = (10 * s).roundToInt()
    if ((size - h) % 2 != 0) h++
    val x = (size - 2 * w - gap) / 2
    return BlockGeometry(x, x + w + gap, (size - h) / 2, w, h, max(1, (1.6f * s).roundToInt()))
}

private sealed interface Block {
    data class Filled(val color: Int) : Block
    data class Outlined(val color: Int) : Block
}

/** [icon] at [size] px as ARGB ints, row by row; transparent outside the blocks and inside an outline. */
fun renderIcon(icon: TrayIcon, size: Int, p: IconPalette): IntArray {
    val (left, right) = when (icon) {
        TrayIcon.Synced -> Block.Filled(p.ink) to Block.Filled(p.ink)
        TrayIcon.Waiting -> Block.Filled(p.ink) to Block.Filled(p.wait)
        TrayIcon.Fault -> Block.Outlined(p.ink2) to Block.Filled(p.fault)
        TrayIcon.Off -> Block.Outlined(p.ink3) to Block.Outlined(p.ink3)
    }
    val g = blockGeometry(size)
    val px = IntArray(size * size)
    fun draw(b: Block, x0: Int) {
        for (y in g.y until g.y + g.height) for (x in x0 until x0 + g.width) {
            val border = x < x0 + g.stroke || x >= x0 + g.width - g.stroke ||
                y < g.y + g.stroke || y >= g.y + g.height - g.stroke
            when (b) {
                is Block.Filled -> px[y * size + x] = b.color
                is Block.Outlined -> if (border) px[y * size + x] = b.color
            }
        }
    }
    draw(left, g.leftX)
    draw(right, g.rightX)
    return px
}

/** ARGB ints as bytes, most significant first (A, R, G, B). */
fun argbBytes(px: IntArray): ByteArray {
    val out = ByteArray(px.size * 4)
    for (i in px.indices) {
        val v = px[i]
        out[4 * i] = (v ushr 24).toByte()
        out[4 * i + 1] = (v ushr 16).toByte()
        out[4 * i + 2] = (v ushr 8).toByte()
        out[4 * i + 3] = v.toByte()
    }
    return out
}

fun iconPixmaps(icon: TrayIcon, p: IconPalette): List<IconPixmap> =
    ICON_SIZES.map { IconPixmap(it, argbBytes(renderIcon(icon, it, p))) }
