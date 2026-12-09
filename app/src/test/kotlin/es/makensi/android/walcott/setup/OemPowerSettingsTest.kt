package es.makensi.android.walcott.setup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Which phones get the "let Walcott start by itself" step (see [OemPowerSettings.makerOf]). */
class OemPowerSettingsTest {

    @Test
    fun `sub-brands are recognised by either build field`() {
        assertEquals(OemPowerSettings.Maker.XIAOMI, OemPowerSettings.makerOf("Xiaomi", "POCO"))
        assertEquals(OemPowerSettings.Maker.XIAOMI, OemPowerSettings.makerOf("Xiaomi", "Redmi"))
        assertEquals(OemPowerSettings.Maker.HUAWEI, OemPowerSettings.makerOf("HONOR", "HONOR"))
        assertEquals(OemPowerSettings.Maker.OPPO, OemPowerSettings.makerOf("OnePlus", "OnePlus"))
        assertEquals(OemPowerSettings.Maker.OPPO, OemPowerSettings.makerOf("realme", "realme"))
        assertEquals(OemPowerSettings.Maker.VIVO, OemPowerSettings.makerOf("vivo", "iQOO"))
        assertEquals(OemPowerSettings.Maker.SAMSUNG, OemPowerSettings.makerOf("samsung", "samsung"))
    }

    @Test
    fun `phones that behave like stock Android are not asked`() {
        assertNull(OemPowerSettings.makerOf("Google", "google"))
        assertNull(OemPowerSettings.makerOf("motorola", "motorola"))
        assertNull(OemPowerSettings.makerOf("HMD Global", "Nokia"))
        assertNull(OemPowerSettings.makerOf("unknown", "generic"))
    }

    @Test
    fun `an Honor phone is sent to Honor's own manager first`() {
        // MagicOS has no com.huawei.systemmanager since the split.
        val first = OemPowerSettings.screensFor(OemPowerSettings.Maker.HUAWEI).first()
        assertEquals("com.hihonor.systemmanager", first.first)
    }

    @Test
    fun `only a Xiaomi parent is also sent to the help channel`() {
        assertEquals(true, OemPowerSettings.opensHelpChannel(OemPowerSettings.Maker.XIAOMI, parent = true))
        assertEquals(false, OemPowerSettings.opensHelpChannel(OemPowerSettings.Maker.XIAOMI, parent = false))
        assertEquals(false, OemPowerSettings.opensHelpChannel(OemPowerSettings.Maker.SAMSUNG, parent = true))
    }
}
