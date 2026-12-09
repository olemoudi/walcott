package es.makensi.android.walcott.data

import es.makensi.android.walcott.rules.AppPolicy
import es.makensi.android.walcott.rules.FamilyConfig
import es.makensi.android.walcott.sync.InstalledAppInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Which preinstalled apps the parent is told a bedtime or a spent day cannot close. */
class UnmanagedPreinstalledTest {

    private val chrome = InstalledAppInfo("com.android.chrome", "Chrome", system = true)
    private val youtube = InstalledAppInfo("com.google.android.youtube", "YouTube", system = true)
    private val gallery = InstalledAppInfo("com.oem.gallery", "Gallery", system = true)
    private val game = InstalledAppInfo("com.game", "Game", system = false)
    private val messages = InstalledAppInfo("com.messages", "Messages", system = true, reachOut = true)
    private val keyboard = InstalledAppInfo("com.keyboard", "Keyboard", system = true, alwaysAvailable = true)
    private val play = InstalledAppInfo("com.android.vending", "Play Store", system = true)

    private val apps = listOf(chrome, youtube, gallery, game, messages, keyboard, play)
    private val hour = 3600L
    private val week = mapOf(
        chrome.packageName to 3 * hour,
        youtube.packageName to 5 * hour,
        gallery.packageName to 60L,
        game.packageName to 9 * hour,
        messages.packageName to 4 * hour,
        keyboard.packageName to 4 * hour,
        play.packageName to 2 * hour,
    )

    @Test
    fun `the preinstalled apps a week went into, most used first`() {
        val hint = ChildStats.unmanagedPreinstalled(apps, FamilyConfig(version = 1), week, AppInventory.PLATFORM_PACKAGES)
        assertEquals(listOf(youtube to 5 * hour, chrome to 3 * hour), hint)
    }

    @Test
    fun `an app already opted in is not offered again`() {
        val cfg = FamilyConfig(
            version = 1,
            perAppPolicies = mapOf(youtube.packageName to AppPolicy(manageSystemApp = true)),
        )
        val hint = ChildStats.unmanagedPreinstalled(apps, cfg, week, AppInventory.PLATFORM_PACKAGES)
        assertEquals(listOf(chrome to 3 * hour), hint)
    }

    @Test
    fun `nothing used, nothing to say`() {
        assertEquals(
            emptyList<Pair<InstalledAppInfo, Long>>(),
            ChildStats.unmanagedPreinstalled(apps, FamilyConfig(version = 1), emptyMap(), AppInventory.PLATFORM_PACKAGES),
        )
    }

    @Test
    fun `an always-available app is never offered`() {
        val cfg = FamilyConfig(version = 1, essentialPackages = setOf(chrome.packageName))
        val hint = ChildStats.unmanagedPreinstalled(apps, cfg, week, AppInventory.PLATFORM_PACKAGES)
        assertEquals(listOf(youtube to 5 * hour), hint)
    }
}
