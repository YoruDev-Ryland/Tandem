package dev.tandem.desktop

import dev.tandem.app.sync.FakeApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MainTest {
    @Test fun version_is_never_blank() {
        assertTrue(tandemVersion().isNotBlank())
    }

    @Test fun launcher_property_names_the_version() {
        val old = System.getProperty("tandem.version")
        try {
            System.setProperty("tandem.version", "1.2.3")
            assertEquals("1.2.3", tandemVersion())
        } finally {
            if (old == null) System.clearProperty("tandem.version") else System.setProperty("tandem.version", old)
        }
    }

    @Test fun core_test_fixtures_are_reachable() = runTest {
        assertEquals(emptyList<Any>(), FakeApi().deliveries())
    }
}
