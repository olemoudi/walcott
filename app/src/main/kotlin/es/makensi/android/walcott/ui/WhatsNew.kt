package es.makensi.android.walcott.ui

import es.makensi.android.walcott.R
import es.makensi.android.walcott.sync.DeviceMode

/**
 * What changed, per release, for the sheet an updated app shows once — on the parent's phone,
 * and only there (see [isAnnouncedOn]).
 *
 * Walcott updates itself silently, so without this the parent's phone simply changes behaviour
 * one morning with no explanation. That is a poor deal in a beta a real family is living in.
 *
 * The text is a `string-array` resource rather than literals, which is what makes it appear in
 * whatever language the app is running in: the same resource resolution as every other string,
 * so a phone set to Spanish (or one using Android's per-app language for Walcott) gets the
 * Spanish list without this code knowing anything about locales.
 *
 * Pure and Android-free apart from the resource ids, so [entriesFor] is unit-tested.
 */
object WhatsNew {

    /**
     * Whether this device shows the sheet at all.
     *
     * Parent phones only. A supervised phone — a child's, or an adult's in assisted mode — did
     * not choose to update and could not have declined it: handing it a list of what changed is
     * explaining a decision that was never theirs, in a modal they have to dismiss before they
     * can use the phone at all. The person who wants to know what changed is the one who runs
     * the family, and they are looking at the phone where the release notes belong.
     */
    fun isAnnouncedOn(mode: DeviceMode): Boolean = mode == DeviceMode.PARENT

    /** One shipped release worth telling people about. */
    data class Release(val versionCode: Int, val name: String, val bulletsRes: Int)

    /**
     * Newest first. A release with nothing user-visible to say simply isn't listed — the sheet
     * then has nothing to show and doesn't appear.
     */
    val RELEASES: List<Release> = listOf(
        Release(174, "0.125.0-beta", R.array.whats_new_0_125_0),
        Release(173, "0.124.0-beta", R.array.whats_new_0_124_0),
        Release(172, "0.123.0-beta", R.array.whats_new_0_123_0),
        Release(171, "0.122.0-beta", R.array.whats_new_0_122_0),
        Release(170, "0.121.0-beta", R.array.whats_new_0_121_0),
        Release(169, "0.120.0-beta", R.array.whats_new_0_120_0),
        Release(168, "0.119.0-beta", R.array.whats_new_0_119_0),
        Release(167, "0.118.0-beta", R.array.whats_new_0_118_0),
        Release(166, "0.117.0-beta", R.array.whats_new_0_117_0),
        Release(165, "0.116.0-beta", R.array.whats_new_0_116_0),
        Release(164, "0.115.0-beta", R.array.whats_new_0_115_0),
        Release(163, "0.114.0-beta", R.array.whats_new_0_114_0),
        Release(162, "0.113.0-beta", R.array.whats_new_0_113_0),
        Release(161, "0.112.0-beta", R.array.whats_new_0_112_0),
        Release(160, "0.111.0-beta", R.array.whats_new_0_111_0),
        Release(159, "0.110.0-beta", R.array.whats_new_0_110_0),
        Release(158, "0.109.0-beta", R.array.whats_new_0_109_0),
        Release(157, "0.108.0-beta", R.array.whats_new_0_108_0),
        Release(156, "0.107.0-beta", R.array.whats_new_0_107_0),
        Release(155, "0.102.0-beta", R.array.whats_new_0_102_0),
        Release(154, "0.101.0-beta", R.array.whats_new_0_101_0),
        Release(153, "0.100.0-beta", R.array.whats_new_0_100_0),
        Release(152, "0.99.0-beta", R.array.whats_new_0_99_0),
        Release(151, "0.98.0-beta", R.array.whats_new_0_98_0),
        Release(150, "0.97.0-beta", R.array.whats_new_0_97_0),
        Release(149, "0.96.0-beta", R.array.whats_new_0_96_0),
        Release(148, "0.95.0-beta", R.array.whats_new_0_95_0),
        Release(147, "0.94.0-beta", R.array.whats_new_0_94_0),
        Release(146, "0.93.0-beta", R.array.whats_new_0_93_0),
        Release(145, "0.92.0-beta", R.array.whats_new_0_92_0),
        Release(144, "0.91.0-beta", R.array.whats_new_0_91_0),
        Release(143, "0.90.0-beta", R.array.whats_new_0_90_0),
        Release(142, "0.89.0-beta", R.array.whats_new_0_89_0),
        Release(141, "0.88.0-beta", R.array.whats_new_0_88_0),
        Release(140, "0.87.0-beta", R.array.whats_new_0_87_0),
        Release(139, "0.86.0-beta", R.array.whats_new_0_86_0),
        Release(138, "0.85.0-beta", R.array.whats_new_0_85_0),
        Release(137, "0.84.0-beta", R.array.whats_new_0_84_0),
        Release(136, "0.83.0-beta", R.array.whats_new_0_83_0),
        Release(135, "0.82.0-beta", R.array.whats_new_0_82_0),
        Release(134, "0.81.0-beta", R.array.whats_new_0_81_0),
        Release(133, "0.80.0-beta", R.array.whats_new_0_80_0),
        Release(132, "0.79.0-beta", R.array.whats_new_0_79_0),
        Release(131, "0.78.0-beta", R.array.whats_new_0_78_0),
        Release(130, "0.77.0-beta", R.array.whats_new_0_77_0),
        Release(125, "0.72.0-beta", R.array.whats_new_0_72_0),
        Release(124, "0.71.0-beta", R.array.whats_new_0_71_0),
        Release(116, "0.63.0-beta", R.array.whats_new_0_63_0),
        Release(115, "0.62.0-beta", R.array.whats_new_0_62_0),
        Release(114, "0.61.0-beta", R.array.whats_new_0_61_0),
        Release(113, "0.60.0-beta", R.array.whats_new_0_60_0),
        Release(112, "0.59.0-beta", R.array.whats_new_0_59_0),
        Release(111, "0.58.0-beta", R.array.whats_new_0_58_0),
        Release(110, "0.57.0-beta", R.array.whats_new_0_57_0),
        Release(109, "0.56.0-beta", R.array.whats_new_0_56_0),
        Release(108, "0.55.0-beta", R.array.whats_new_0_55_0),
        Release(107, "0.54.0-beta", R.array.whats_new_0_54_0),
        Release(106, "0.53.0-beta", R.array.whats_new_0_53_0),
        Release(105, "0.52.0-beta", R.array.whats_new_0_52_0),
        Release(104, "0.51.0-beta", R.array.whats_new_0_51_0),
        Release(103, "0.50.0-beta", R.array.whats_new_0_50_0),
        Release(102, "0.49.0-beta", R.array.whats_new_0_49_0),
        Release(101, "0.48.0-beta", R.array.whats_new_0_48_0),
        Release(100, "0.47.0-beta", R.array.whats_new_0_47_0),
        Release(99, "0.46.0-beta", R.array.whats_new_0_46_0),
        Release(98, "0.45.0-beta", R.array.whats_new_0_45_0),
        Release(97, "0.44.0-beta", R.array.whats_new_0_44_0),
        Release(96, "0.43.0-beta", R.array.whats_new_0_43_0),
        Release(95, "0.42.0-beta", R.array.whats_new_0_42_0),
        Release(94, "0.41.0-beta", R.array.whats_new_0_41_0),
        Release(93, "0.40.0-beta", R.array.whats_new_0_40_0),
        Release(92, "0.39.0-beta", R.array.whats_new_0_39_0),
        Release(91, "0.38.0-beta", R.array.whats_new_0_38_0),
    )

    /**
     * What to show on a device that last saw [lastSeenVersionCode] and now runs [currentVersionCode]:
     * every release newer than the one last seen, newest first.
     *
     * Empty on a fresh install ([lastSeenVersionCode] 0), because a first launch is not an
     * update and a list of changes from a version they never ran is noise at the worst moment.
     * Empty too when nothing is newer — including on a downgrade, where the honest answer is
     * that we have nothing to announce.
     */
    fun entriesFor(
        lastSeenVersionCode: Int,
        currentVersionCode: Int,
        releases: List<Release> = RELEASES,
    ): List<Release> {
        if (lastSeenVersionCode <= 0) return emptyList()
        return releases
            .filter { it.versionCode in (lastSeenVersionCode + 1)..currentVersionCode }
            .sortedByDescending { it.versionCode }
    }
}
