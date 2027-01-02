package dev.alezoex.burya

import org.junit.Assert.*
import org.junit.Test

class AutoUpdateTest {
    private val saved = mutableMapOf<String, Boolean>()

    private fun AutoUpdate.enabled(wifi: Boolean, cellular: Boolean) =
        allows(wifi, cellular) { key, fallback -> saved[key] ?: fallback }

    @Test fun onlyWifiIsEnabledByDefault() {
        for (update in AutoUpdate.entries) {
            assertTrue(update.enabled(true, false))
            assertFalse(update.enabled(false, true))
            assertFalse(update.enabled(false, false))
            assertFalse(update.enabled(true, true))
        }
    }

    @Test fun aReaderWhoDisabledOldVersionChecksDoesNotGetThemBack() {
        saved["automatic"] = false
        assertFalse(AutoUpdate.APP.enabled(true, false))
        assertFalse(AutoUpdate.APP.enabled(false, true))
        assertTrue(AutoUpdate.BOOK.enabled(true, false))
    }

    @Test fun bookAndAppHaveIndependentNetworkPreferences() {
        saved[AutoUpdate.BOOK.cellularKey] = true
        saved[AutoUpdate.BOOK.wifiKey] = false
        assertTrue(AutoUpdate.BOOK.enabled(false, true))
        assertFalse(AutoUpdate.BOOK.enabled(true, false))
        assertTrue(AutoUpdate.APP.enabled(true, false))
        assertFalse(AutoUpdate.APP.enabled(false, true))
        saved[AutoUpdate.APP.cellularKey] = true
        assertFalse(AutoUpdate.BOOK.enabled(true, true))
        assertTrue(AutoUpdate.APP.enabled(true, true))
        assertFalse(AutoUpdate.APP.enabled(false, false))
    }

    @Test fun bothSwitchesOffBlockAllAutomaticTraffic() {
        for (update in AutoUpdate.entries) {
            saved[update.wifiKey] = false
            saved[update.cellularKey] = false
            for (wifi in listOf(false, true)) for (mobile in listOf(false, true)) {
                assertFalse(update.enabled(wifi, mobile))
            }
        }
    }
}
