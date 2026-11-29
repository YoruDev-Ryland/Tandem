package dev.tandem.desktop.ui

import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class AppIconTest {
    @Test fun `the window icon is the Tandem mark, 256 square`() {
        assertEquals(Size(256f, 256f), loadAppIcon()!!.intrinsicSize)
    }
}
