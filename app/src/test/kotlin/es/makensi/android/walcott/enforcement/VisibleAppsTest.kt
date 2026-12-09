package es.makensi.android.walcott.enforcement

import es.makensi.android.walcott.enforcement.VisibleApps.Event
import es.makensi.android.walcott.enforcement.VisibleApps.Kind.CLEARED
import es.makensi.android.walcott.enforcement.VisibleApps.Kind.PAUSED
import es.makensi.android.walcott.enforcement.VisibleApps.Kind.RESUMED
import es.makensi.android.walcott.enforcement.VisibleApps.Kind.STOPPED
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** What is on screen, folded from activity events — every window, not only the one in front. */
class VisibleAppsTest {

    private val game = "com.game"
    private val youtube = "com.google.android.youtube"
    private val chrome = "com.android.chrome"
    private val launcher = "com.launcher"

    private fun fold(vararg events: Event) = VisibleApps().apply { applyAll(events.toList()) }

    @Test
    fun `an ordinary switch leaves one app on screen`() {
        val apps = fold(
            Event(RESUMED, game, "Main"),
            Event(PAUSED, game, "Main"),
            Event(RESUMED, chrome, "Browser"),
            Event(STOPPED, game, "Main"),
        )
        assertEquals(chrome, apps.primary)
        assertEquals(setOf(chrome), apps.packages)
    }

    @Test
    fun `a video in picture-in-picture stays on screen over the game`() {
        val apps = fold(
            Event(RESUMED, game, "Main"),
            Event(PAUSED, game, "Main"),
            Event(RESUMED, youtube, "Watch"),
            Event(STOPPED, game, "Main"),
            // The video shrinks into its window: paused, not stopped, and the game comes back.
            Event(PAUSED, youtube, "Watch"),
            Event(RESUMED, game, "Main"),
        )
        assertEquals(game, apps.primary, "the game is the app in front")
        assertEquals(setOf(game, youtube), apps.packages, "and the video is still being watched")
    }

    @Test
    fun `picture-in-picture over the home screen is still the video`() {
        val apps = fold(
            Event(RESUMED, youtube, "Watch"),
            Event(PAUSED, youtube, "Watch"),
            Event(RESUMED, launcher, "Home"),
        )
        assertEquals(launcher, apps.primary)
        assertEquals(setOf(launcher, youtube), apps.packages)
    }

    @Test
    fun `split screen shows both halves`() {
        val apps = fold(
            Event(RESUMED, chrome, "Browser"),
            Event(RESUMED, youtube, "Watch"),
        )
        assertEquals(youtube, apps.primary, "the one touched last is in front")
        assertEquals(setOf(chrome, youtube), apps.packages)
    }

    @Test
    fun `closing the floating window takes it off the screen`() {
        val apps = fold(
            Event(RESUMED, youtube, "Watch"),
            Event(PAUSED, youtube, "Watch"),
            Event(RESUMED, game, "Main"),
            Event(STOPPED, youtube, "Watch"),
        )
        assertEquals(setOf(game), apps.packages)
    }

    @Test
    fun `one of two activities of an app stopping does not hide the other`() {
        val apps = fold(
            Event(RESUMED, chrome, "Tab1"),
            Event(RESUMED, chrome, "Tab2"),
            Event(STOPPED, chrome, "Tab1"),
        )
        assertEquals(setOf(chrome), apps.packages)
        assertEquals(chrome, apps.primary)
    }

    @Test
    fun `the screen going off clears everything, and a stop that was lost with it`() {
        val apps = fold(
            Event(RESUMED, game, "Main"),
            Event(CLEARED, "android"),
        )
        assertNull(apps.primary)
        assertEquals(emptySet<String>(), apps.packages)
    }

    @Test
    fun `folding the same events twice changes nothing`() {
        val events = listOf(
            Event(RESUMED, game, "Main"),
            Event(PAUSED, game, "Main"),
            Event(RESUMED, youtube, "Watch"),
            Event(STOPPED, game, "Main"),
        )
        val once = VisibleApps().apply { applyAll(events) }
        // The sampler re-reads a few seconds of overlap on every query.
        val twice = VisibleApps().apply { applyAll(events); applyAll(events.takeLast(2)) }
        assertEquals(once.packages, twice.packages)
        assertEquals(once.primary, twice.primary)
    }

    @Test
    fun `more apps than a screen can show keeps only the one in front`() {
        val apps = fold(
            Event(PAUSED, "a.one"),
            Event(PAUSED, "b.two"),
            Event(PAUSED, "c.three"),
            Event(PAUSED, "d.four"),
            Event(RESUMED, game, "Main"),
        )
        assertEquals(setOf(game), apps.packages)
        assertEquals(game, apps.primary)
    }

    @Test
    fun `nothing seen, nothing on screen`() {
        val apps = VisibleApps()
        assertNull(apps.primary)
        assertEquals(emptySet<String>(), apps.packages)
    }
}
