package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.JreVersion

/**
 * Verified Android Bionic OpenJDK JRE 17 & JRE 21 download registry and mirror resolver.
 *
 * Primary source: AngelAuraMC/angelauramc-openjdk-build (maintained Amethyst/Pojav successor,
 * compiled with Android NDK + termux-elf-cleaner for Android API 24+).
 * Secondary fallback (JRE 17): PojavLauncherTeam/android-openjdk-build-multiarch.
 */
object JreDownloadSpec {

    val DEFAULT_CHINA_MIRRORS: List<String> = listOf(
        "https://gh-proxy.com/",
        "https://ghproxy.net/",
        "https://ghfast.top/",
    )

    /**
     * Maps Android ABI strings from Build.SUPPORTED_ABIS into canonical JRE architecture tokens.
     */
    fun normalizeAbi(abi: String): String? = when (abi.trim().lowercase()) {
        "arm64-v8a", "aarch64", "arm64" -> "arm64-v8a"
        "armeabi-v7a", "armeabi", "arm", "aarch32" -> "armeabi-v7a"
        "x86_64", "amd64" -> "x86_64"
        "x86", "i386", "i686" -> "x86"
        else -> null
    }

    /**
     * Selects the best supported Android ABI from a prioritized list (e.g. Build.SUPPORTED_ABIS).
     */
    fun resolveBestAbi(supportedAbis: List<String>): String {
        for (abi in supportedAbis) {
            val normalized = normalizeAbi(abi)
            if (normalized != null) return normalized
        }
        return "arm64-v8a"
    }

    /**
     * Returns verified direct GitHub release download URLs for the requested [version] and [abi],
     * ordered from newest/preferred to fallback.
     */
    fun directGithubUrls(version: JreVersion, abi: String): List<String> {
        val normalizedAbi = normalizeAbi(abi) ?: "arm64-v8a"
        val archToken = when (normalizedAbi) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a" -> "arm"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> "arm64"
        }

        return when (version) {
            JreVersion.JAVA_17 -> buildList {
                add(
                    "https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/" +
                        "download_jre17/jre17-android-$archToken.tar.xz"
                )
                add(
                    "https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/" +
                        "download/jre17-android-$archToken.tar.xz"
                )
                pojavJre17FallbackUrl(normalizedAbi)?.let { add(it) }
            }

            JreVersion.JAVA_21 -> listOf(
                "https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/" +
                    "download_jre21/jre21-android-$archToken.tar.xz",
                "https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/" +
                    "download/jre21-android-$archToken.tar.xz",
            )
        }
    }

    private fun pojavJre17FallbackUrl(normalizedAbi: String): String? = when (normalizedAbi) {
        "arm64-v8a" ->
            "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/" +
                "jre17-ec28559/jre17-arm64-20210825-release.tar.xz"
        "armeabi-v7a" ->
            "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/" +
                "jre17-ec28559/jre17-arm-20210914-release.tar.xz"
        "x86_64" ->
            "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/" +
                "jre17-ec28559/jre17-x86_64-20210825-release.tar.xz"
        "x86" ->
            "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/" +
                "jre17-ec28559/jre17-x86-20220225-release.tar.xz"
        else -> null
    }

    /**
     * Applies a mirror prefix cleanly to a full GitHub URL.
     */
    fun applyMirrorPrefix(mirrorPrefix: String, targetUrl: String): String {
        val trimmed = mirrorPrefix.trim()
        if (trimmed.isEmpty()) return targetUrl
        val normalizedPrefix = if (trimmed.endsWith("/")) trimmed else "$trimmed/"
        return normalizedPrefix + targetUrl
    }

    /**
     * Builds ordered mirror-first + direct fallback candidates for any GitHub release/raw URL
     * (custom mirror -> China GitHub proxies when [useChinaMirror] is true -> direct URL).
     * Non-GitHub URLs (e.g., localhost MockWebServer URLs in tests) are returned untouched when
     * no proxy is applicable, keeping custom mirror prefixes optional for GitHub hosts.
     */
    fun buildMirrorCandidates(
        targetUrl: String,
        useChinaMirror: Boolean,
        customMirrorUrl: String = "",
    ): List<String> {
        val cleanTarget = targetUrl.trim()
        if (cleanTarget.isEmpty()) return emptyList()

        val candidates = LinkedHashSet<String>()
        val isGitHubUrl = cleanTarget.startsWith("https://github.com/", ignoreCase = true) ||
            cleanTarget.startsWith("https://raw.githubusercontent.com/", ignoreCase = true) ||
            cleanTarget.startsWith("https://objects.githubusercontent.com/", ignoreCase = true)

        val trimmedCustom = customMirrorUrl.trim()
        if (trimmedCustom.isNotEmpty() && isGitHubUrl) {
            candidates.add(applyMirrorPrefix(trimmedCustom, cleanTarget))
        }

        if (useChinaMirror && isGitHubUrl) {
            for (mirror in DEFAULT_CHINA_MIRRORS) {
                candidates.add(applyMirrorPrefix(mirror, cleanTarget))
            }
        }

        candidates.add(cleanTarget)
        return candidates.toList()
    }

    /**
     * Builds the ordered list of candidate download URLs.
     * When [useChinaMirror] is enabled (or [customMirrorUrl] is provided), mirrored URLs are
     * tried first, ALWAYS followed by direct GitHub URLs as automatic fallback.
     */
    fun buildCandidateUrls(
        version: JreVersion,
        abi: String,
        useChinaMirror: Boolean,
        customMirrorUrl: String = "",
    ): List<String> {
        val directUrls = directGithubUrls(version, abi)
        val candidates = LinkedHashSet<String>()
        val trimmedCustom = customMirrorUrl.trim()

        if (trimmedCustom.isNotEmpty()) {
            val primary = directUrls.first()
            candidates.add(applyMirrorPrefix(trimmedCustom, primary))
        }

        if (useChinaMirror) {
            val primary = directUrls.first()
            for (mirror in DEFAULT_CHINA_MIRRORS) {
                candidates.add(applyMirrorPrefix(mirror, primary))
            }
            // Also try primary mirror against secondary fallback archive (e.g. Pojav JRE 17)
            if (directUrls.size > 1) {
                candidates.add(applyMirrorPrefix(DEFAULT_CHINA_MIRRORS.first(), directUrls.last()))
            }
        }

        candidates.addAll(directUrls)
        return candidates.toList()
    }
}
