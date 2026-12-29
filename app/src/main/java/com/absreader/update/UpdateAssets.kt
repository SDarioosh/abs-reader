package com.absreader.update

/**
 * Which APK of a release this build installs. Each release has two: the foss build
 * (`abs-reader-v1.2.3.apk`, the name every earlier release used, so existing installs keep
 * updating) and the play build with Google Cast (`abs-reader-with-cast-v1.2.3.apk`). The play name
 * sorts after the foss one, and the release workflow uploads it second, so older versions of the
 * updater, which took the first APK, still pick the foss build.
 */
object UpdateAssets {
    /** The start of the play build's APK name. */
    const val CAST_PREFIX = "abs-reader-with-cast-"

    /** The APK for the build flavor [flavor] ("foss" or "play", as in BuildConfig.FLAVOR), or null when the release has none. */
    fun pick(assets: List<GitHubAsset>, flavor: String): GitHubAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val cast = flavor.equals("play", ignoreCase = true)
        return apks.firstOrNull { it.name.startsWith(CAST_PREFIX, ignoreCase = true) == cast }
    }
}
