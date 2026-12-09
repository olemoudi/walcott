package es.makensi.android.walcott.enforcement

/**
 * Which apps are on screen, folded from the platform's activity events — pure, so the rules of it
 * are unit-tested rather than reasoned about on a phone.
 *
 * "The foreground app" used to be the last one RESUMED, and nothing else. That is one app, and a
 * screen can show several: a video in picture-in-picture over a game, two apps in split screen, an
 * OEM's floating window. Only the one most recently touched was ever counted, so a YouTube window
 * floating over the home screen spent nothing for an evening, and over a game it spent the game's
 * time instead of its own.
 *
 * So this keeps every activity that is VISIBLE: a resumed one is, a paused one still is (that is
 * what picture-in-picture is, and what the unfocused half of a split screen is on older builds),
 * and a stopped or destroyed one is not. Keyed by package and class, since a package can show two
 * activities at once and one of them stopping does not hide the other.
 *
 * Events are folded in order and folding the same events twice changes nothing — the sampler
 * re-reads a few seconds of overlap on every query so that none is missed at the seam.
 */
class VisibleApps {

    enum class Kind { RESUMED, PAUSED, STOPPED, CLEARED }

    /** One activity event, already translated from the platform's. [cls] may be empty. */
    data class Event(val kind: Kind, val pkg: String, val cls: String = "")

    /** Visible activities, in the order they were last resumed (the newest last). */
    private val visible = LinkedHashMap<String, String>()

    /** The app most recently brought to the front that is still on screen — "the foreground app". */
    var primary: String? = null
        private set

    /** Every package with something on screen, [primary] included. */
    val packages: Set<String> get() = visible.values.toSet()

    fun apply(event: Event) {
        val key = "${event.pkg}/${event.cls}"
        when (event.kind) {
            Kind.RESUMED -> {
                // Re-inserted so the order is "most recently resumed last".
                visible.remove(key)
                visible[key] = event.pkg
            }
            // Still visible. Added if unknown: a picture-in-picture window brought back with the
            // screen may only ever report that it is paused.
            Kind.PAUSED -> if (key !in visible) visible[key] = event.pkg
            Kind.STOPPED -> visible.remove(key)
            Kind.CLEARED -> visible.clear()
        }
        primary = if (event.kind == Kind.RESUMED) event.pkg else visible.values.lastOrNull()?.let { last ->
            // The front stays where it was while it is still on screen: a game whose PiP video
            // pauses is still the game in front.
            primary?.takeIf { it in visible.values } ?: last
        }
        // More packages on screen than a phone can show is a lost event — an activity whose stop
        // never arrived — and every one of them would be charged for ever. Keep only the front.
        if (visible.values.toSet().size > MAX_PLAUSIBLE) {
            visible.entries.retainAll { it.value == primary }
        }
    }

    fun applyAll(events: Iterable<Event>) = events.forEach(::apply)

    /** Forgets everything: nothing known is on screen. */
    fun clear() {
        visible.clear()
        primary = null
    }

    companion object {
        /** Split screen of two plus a picture-in-picture window, plus one for an OEM's floating one. */
        const val MAX_PLAUSIBLE = 4
    }
}
