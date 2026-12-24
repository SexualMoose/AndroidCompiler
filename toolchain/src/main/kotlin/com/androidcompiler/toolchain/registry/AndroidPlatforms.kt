package com.androidcompiler.toolchain.registry

/**
 * Google's Android SDK platform downloads, by the name used in `compileSdk`.
 * Sizes and SHA-1 checksums are from Google's repository index
 * (https://dl.google.com/android/repository/repository2-3.xml, read 2026-12-24).
 */
object AndroidPlatforms {

    data class Platform(
        /** "35", "36.1", ... as used in a platform folder name (`android-<key>`). */
        val key: String,
        val zip: String,
        val size: Long,
        val sha1: String
    ) {
        val url: String get() = "https://dl.google.com/android/repository/$zip"
        val folderName: String get() = "android-$key"
        val apiLevel: Int get() = key.substringBefore('.').toInt()
    }

    private val all = listOf(
        Platform("28", "platform-28_r06.zip", 75_565_084, "9a4e52b1d55bd2e24216b150aafae2503d3efba6"),
        Platform("29", "platform-29_r05.zip", 78_293_913, "9d8a7e0ffa5168dbca6c60355b9129c6c7572aff"),
        Platform("30", "platform-30_r03.zip", 52_328_361, "e7c6280901dcfa511af098d67dd88c4dfcbc6ea2"),
        Platform("31", "platform-31_r01.zip", 56_475_526, "ca5bcaa565cb37e9d287051d6dd0e49a5426ec29"),
        Platform("32", "platform-32_r01.zip", 66_108_299, "afae86ed55d29733d50996ffed832f2d1bd75b9a"),
        Platform("33", "platform-33-ext3_r03.zip", 67_334_237, "394bc86d8d3452aa4d419b67743025a6fb2cd9d0"),
        Platform("34", "platform-34-ext7_r03.zip", 63_180_081, "1f2e9478d6a7601425ceaa553311dc43191f103d"),
        Platform("35", "platform-35_r02.zip", 64_273_788, "0bb560a90a7a2cbd0dd8348224d518b638fe7949"),
        Platform("36", "platform-36_r02.zip", 65_878_410, "2c1a80dd4d9f7d0e6dd336ec603d9b5c55a6f576"),
        Platform("36.1", "platform-36.1_r01.zip", 66_270_841, "f87dc23b7ddba6934908da6cfb58fd5b258077ce"),
        Platform("37.0", "platform-37.0_r02.zip", 67_281_901, "ed8ebf7f8822a4de5686d427f237d2fa30ff7410")
    )

    fun find(key: String): Platform? {
        val clean = key.trim().removePrefix("android-")
        return all.firstOrNull { it.key == clean }
            ?: all.firstOrNull { it.key == "$clean.0" }      // "37" → "37.0"
    }

    fun keys(): List<String> = all.map { it.key }

    /** Whole-number levels, for the override menu. */
    fun intLevels(): List<Int> = all.filter { '.' !in it.key }.map { it.key.toInt() }

    /**
     * The Android SDK Build-Tools version each Android Gradle Plugin (AGP)
     * release asks for when a project does not name one.
     */
    fun defaultBuildTools(agpVersion: String?): String {
        val parts = agpVersion?.split('.')?.mapNotNull { it.toIntOrNull() }.orEmpty()
        val major = parts.getOrNull(0) ?: return "35.0.0"
        val minor = parts.getOrNull(1) ?: 0
        return when {
            major >= 9 -> "36.0.0"
            major == 8 && minor >= 8 -> "35.0.0"
            major == 8 && minor >= 2 -> "34.0.0"
            major == 8 && minor == 1 -> "33.0.1"
            else -> "30.0.3"
        }
    }

    /** Build-Tools folders created so that any plugin version finds the one it asks for. */
    val buildToolsVersions = listOf("30.0.3", "33.0.1", "34.0.0", "35.0.0", "36.0.0")
}
