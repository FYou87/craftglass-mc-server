package com.craftglass.mcserver.runtime

/**
 * Verified GitHub Release download catalog for built-in Android-compatible tunnel clients:
 * - `frpc` (`fatedier/frp` v0.73.0 — native `android_arm64` primary + `linux_*` fallback)
 * - `npc` (`djylb/nps` v0.35.8 — native `android_arm64` primary + `linux_*` + `ehang-io/nps` v0.26.10 fallback)
 *
 * All downloads route through [JreDownloadSpec.buildMirrorCandidates] for fast China access with
 * automatic direct-GitHub fallback.
 */
object TunnelBinarySpec {

    const val BINARY_FRPC = "frpc"
    const val BINARY_NPC = "npc"

    const val FRPC_VERSION = "0.73.0"
    const val NPC_VERSION = "0.35.8"
    const val NPC_LEGACY_VERSION = "0.26.10"

    val BUILT_IN_KEYS: List<String> = listOf(BINARY_FRPC, BINARY_NPC)

    fun displayNameFor(binaryKey: String): String = when (binaryKey.lowercase()) {
        BINARY_FRPC -> "FRP 客户端 (frpc)"
        BINARY_NPC -> "NPS 客户端 (npc)"
        else -> "自定义穿透程序 ($binaryKey)"
    }

    fun versionHintFor(binaryKey: String): String = when (binaryKey.lowercase()) {
        BINARY_FRPC -> "v$FRPC_VERSION"
        BINARY_NPC -> "v$NPC_VERSION"
        else -> ""
    }

    /**
     * Returns live-verified direct GitHub release archive URLs for [binaryKey] and [abi],
     * ordered from native Android build to static Linux fallback.
     */
    fun directGithubUrls(binaryKey: String, abi: String): List<String> {
        val normalizedAbi = JreDownloadSpec.normalizeAbi(abi) ?: "arm64-v8a"
        return when (binaryKey.lowercase()) {
            BINARY_FRPC -> when (normalizedAbi) {
                "arm64-v8a" -> listOf(
                    "https://github.com/fatedier/frp/releases/download/v$FRPC_VERSION/frp_${FRPC_VERSION}_android_arm64.tar.gz",
                    "https://github.com/fatedier/frp/releases/download/v$FRPC_VERSION/frp_${FRPC_VERSION}_linux_arm64.tar.gz",
                )
                "armeabi-v7a" -> listOf(
                    "https://github.com/fatedier/frp/releases/download/v$FRPC_VERSION/frp_${FRPC_VERSION}_linux_arm_hf.tar.gz",
                    "https://github.com/fatedier/frp/releases/download/v$FRPC_VERSION/frp_${FRPC_VERSION}_linux_arm.tar.gz",
                )
                "x86_64" -> listOf(
                    "https://github.com/fatedier/frp/releases/download/v$FRPC_VERSION/frp_${FRPC_VERSION}_linux_amd64.tar.gz",
                )
                else -> emptyList()
            }

            BINARY_NPC -> when (normalizedAbi) {
                "arm64-v8a" -> listOf(
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/android_arm64_client.tar.gz",
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/linux_arm64_client.tar.gz",
                    "https://github.com/ehang-io/nps/releases/download/v$NPC_LEGACY_VERSION/linux_arm64_client.tar.gz",
                )
                "armeabi-v7a" -> listOf(
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/linux_arm_v7_client.tar.gz",
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/linux_arm_client.tar.gz",
                    "https://github.com/ehang-io/nps/releases/download/v$NPC_LEGACY_VERSION/linux_arm_v7_client.tar.gz",
                )
                "x86_64" -> listOf(
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/linux_amd64_client.tar.gz",
                    "https://github.com/ehang-io/nps/releases/download/v$NPC_LEGACY_VERSION/linux_amd64_client.tar.gz",
                )
                "x86" -> listOf(
                    "https://github.com/djylb/nps/releases/download/v$NPC_VERSION/linux_386_client.tar.gz",
                    "https://github.com/ehang-io/nps/releases/download/v$NPC_LEGACY_VERSION/linux_386_client.tar.gz",
                )
                else -> emptyList()
            }

            else -> emptyList()
        }
    }

    /**
     * Builds ordered mirror-first + direct GitHub candidate URLs for [binaryKey] & [abi].
     */
    fun buildCandidateUrls(
        binaryKey: String,
        abi: String,
        useChinaMirror: Boolean,
        customMirrorUrl: String = "",
    ): List<String> {
        val directUrls = directGithubUrls(binaryKey, abi)
        if (directUrls.isEmpty()) return emptyList()

        val candidates = LinkedHashSet<String>()
        // Primary URL with custom + China proxy mirrors first
        val primaryMirrors = JreDownloadSpec.buildMirrorCandidates(
            targetUrl = directUrls.first(),
            useChinaMirror = useChinaMirror,
            customMirrorUrl = customMirrorUrl,
        )
        // Add mirrored variants first (everything except direct tail), then secondary mirrored fallback, then all direct URLs
        for (url in primaryMirrors) {
            if (url != directUrls.first()) {
                candidates.add(url)
            }
        }
        if (useChinaMirror && directUrls.size > 1) {
            val secondaryMirrored = JreDownloadSpec.applyMirrorPrefix(
                JreDownloadSpec.DEFAULT_CHINA_MIRRORS.first(),
                directUrls[1],
            )
            candidates.add(secondaryMirrored)
        }
        candidates.addAll(directUrls)
        return candidates.toList()
    }
}
