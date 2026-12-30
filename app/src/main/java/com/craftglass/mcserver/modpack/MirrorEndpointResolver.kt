package com.craftglass.mcserver.modpack

/**
 * Resolves primary + automatic fallback endpoint URLs for Modrinth, PaperMC, Purpur,
 * Fabric, Mojang Vanilla, Forge, NeoForge, Quilt, and Maven libraries.
 *
 * When [useChinaMirror] is enabled, verified China mirror URLs (MCIM for Modrinth API/CDN,
 * BMCLAPI + direct OpenBMCLAPI China nodes + Aliyun Maven + CreeperHost for Mojang/Fabric/Forge/NeoForge)
 * are returned first followed by official upstream URL(s) so downloads never hard-fail if any single
 * mirror node or upstream host is unreachable.
 */
class MirrorEndpointResolver(
    val modrinthApiBase: String = DEFAULT_MODRINTH_API_BASE,
    val mcimModrinthApiBase: String = DEFAULT_MCIM_MODRINTH_API_BASE,
    val modrinthCdnBase: String = DEFAULT_MODRINTH_CDN_BASE,
    val mcimCdnBase: String = DEFAULT_MCIM_CDN_BASE,
    val paperApiBase: String = DEFAULT_PAPER_API_BASE,
    val purpurApiBase: String = DEFAULT_PURPUR_API_BASE,
    val fabricMetaBase: String = DEFAULT_FABRIC_META_BASE,
    val mojangMetaBase: String = DEFAULT_MOJANG_META_BASE,
    val bmclapiBase: String = DEFAULT_BMCLAPI_BASE,
    val forgePromotionsBase: String = DEFAULT_FORGE_PROMOTIONS_BASE,
    val forgeMavenBase: String = DEFAULT_FORGE_MAVEN_BASE,
    val neoForgeMavenBase: String = DEFAULT_NEOFORGE_MAVEN_BASE,
    val quiltMetaBase: String = DEFAULT_QUILT_META_BASE,
    @Volatile var customMirrorBase: String = "",
    private val directBmclMavenBase: String? = null,
    private val aliyunMavenBase: String? = null,
    private val creeperHostMavenBase: String? = null,
) {

    private val effectiveDirectBmclBase: String
        get() = (directBmclMavenBase
            ?: if (bmclapiBase == DEFAULT_BMCLAPI_BASE) DEFAULT_DIRECT_BMCL_MAVEN_BASE else "")
            .trim()
            .trimEnd('/')

    private val effectiveAliyunMavenBase: String
        get() = (aliyunMavenBase
            ?: if (bmclapiBase == DEFAULT_BMCLAPI_BASE) DEFAULT_ALIYUN_MAVEN_BASE else "")
            .trim()
            .trimEnd('/')

    private val effectiveCreeperHostBase: String
        get() = (creeperHostMavenBase
            ?: if (forgeMavenBase == DEFAULT_FORGE_MAVEN_BASE) DEFAULT_CREEPERHOST_MAVEN_BASE else "")
            .trim()
            .trimEnd('/')

    fun modrinthApiUrls(pathAndQuery: String, useChinaMirror: Boolean): List<String> {
        val clean = pathAndQuery.trimStart('/')
        val official = "${modrinthApiBase.trimEnd('/')}/$clean"
        if (!useChinaMirror) return listOf(official)
        val mirror = "${mcimModrinthApiBase.trimEnd('/')}/$clean"
        return distinctUrls(mirror, official)
    }

    fun paperApiUrls(pathAndQuery: String, @Suppress("UNUSED_PARAMETER") useChinaMirror: Boolean): List<String> {
        val clean = pathAndQuery.trimStart('/')
        val official = "${paperApiBase.trimEnd('/')}/$clean"
        return listOf(official)
    }

    fun purpurApiUrls(pathAndQuery: String, @Suppress("UNUSED_PARAMETER") useChinaMirror: Boolean): List<String> {
        val clean = pathAndQuery.trimStart('/')
        val official = "${purpurApiBase.trimEnd('/')}/$clean"
        return listOf(official)
    }

    /**
     * Resolves Fabric Meta API endpoints.
     * Note: BMCLAPI mirrors `/fabric-meta/v2/versions/{game,loader,installer}` but does NOT serve
     * `/server/jar` (returns HTTP 404), so `/server/jar` always routes directly to official Fabric Meta.
     */
    fun fabricMetaUrls(pathAndQuery: String, useChinaMirror: Boolean): List<String> {
        val clean = pathAndQuery.trimStart('/')
        val official = "${fabricMetaBase.trimEnd('/')}/$clean"
        if (!useChinaMirror || clean.endsWith("/server/jar")) {
            return listOf(official)
        }
        val mirror = "${bmclapiBase.trimEnd('/')}/fabric-meta/v2/$clean"
        return distinctUrls(mirror, official)
    }

    fun mojangManifestUrls(useChinaMirror: Boolean): List<String> {
        val official = "${mojangMetaBase.trimEnd('/')}/mc/game/version_manifest_v2.json"
        if (!useChinaMirror) return listOf(official)
        val mirror = "${bmclapiBase.trimEnd('/')}/mc/game/version_manifest_v2.json"
        return distinctUrls(mirror, official)
    }

    fun forgePromotionsUrls(@Suppress("UNUSED_PARAMETER") useChinaMirror: Boolean): List<String> {
        return listOf("${forgePromotionsBase.trimEnd('/')}/net/minecraftforge/forge/promotions_slim.json")
    }

    fun forgeMcListMirrorUrl(mcVersion: String): String =
        "${bmclapiBase.trimEnd('/')}/forge/minecraft/${mcVersion.trim()}"

    fun forgeInstallerUrls(
        mcVersion: String,
        forgeVersion: String,
        useChinaMirror: Boolean,
    ): List<String> {
        val cleanMc = mcVersion.trim()
        val rawForge = forgeVersion.trim()
        val cleanForgeVer = rawForge.removePrefix("$cleanMc-")
        val fullVersion = "$cleanMc-$cleanForgeVer"
        val relPath = "net/minecraftforge/forge/$fullVersion/forge-$fullVersion-installer.jar"
        val official = "${forgeMavenBase.trimEnd('/')}/$relPath"
        val creeperHost = effectiveCreeperHostBase.takeIf { it.isNotEmpty() }?.let { "$it/$relPath" }

        if (!useChinaMirror) {
            return distinctUrls(official, creeperHost)
        }

        val result = LinkedHashSet<String>()
        prependCustomMirror(result, official)
        effectiveDirectBmclBase.takeIf { it.isNotEmpty() }?.let { result.add("$it/$relPath") }
        result.add("${bmclapiBase.trimEnd('/')}/maven/$relPath")
        result.add(
            "${bmclapiBase.trimEnd('/')}/forge/download?mcversion=$cleanMc&version=$cleanForgeVer&category=installer&format=jar",
        )
        creeperHost?.let { result.add(it) }
        result.add(official)
        return result.toList()
    }

    fun neoForgeVersionsUrls(@Suppress("UNUSED_PARAMETER") useChinaMirror: Boolean): List<String> {
        return listOf("${neoForgeMavenBase.trimEnd('/')}/api/maven/versions/releases/net/neoforged/neoforge")
    }

    fun neoForgeMcListMirrorUrl(mcVersion: String): String =
        "${bmclapiBase.trimEnd('/')}/neoforge/list/${mcVersion.trim()}"

    fun neoForgeInstallerUrls(
        neoForgeVersion: String,
        useChinaMirror: Boolean,
        mcVersion: String? = null,
    ): List<String> {
        val clean = neoForgeVersion.trim()
        // Historical NeoForge 1.20.1 (47.1.x) lives under net/neoforged/forge/1.20.1-<ver>/
        val relPath = if (clean.startsWith("47.")) {
            val mc = mcVersion?.takeIf { it.isNotBlank() } ?: "1.20.1"
            val full = if (clean.startsWith("$mc-")) clean else "$mc-$clean"
            "net/neoforged/forge/$full/forge-$full-installer.jar"
        } else {
            "net/neoforged/neoforge/$clean/neoforge-$clean-installer.jar"
        }
        val official = "${neoForgeMavenBase.trimEnd('/')}/releases/$relPath"
        if (!useChinaMirror) return listOf(official)

        val result = LinkedHashSet<String>()
        prependCustomMirror(result, official)
        effectiveDirectBmclBase.takeIf { it.isNotEmpty() }?.let { result.add("$it/$relPath") }
        result.add("${bmclapiBase.trimEnd('/')}/maven/$relPath")
        result.add(official)
        return result.toList()
    }

    /**
     * Resolves an ordered multi-mirror candidate list for a Forge/NeoForge/Mojang Maven library
     * identified by its relative Maven path (e.g. `org/ow2/asm/asm/9.5/asm-9.5.jar`).
     */
    fun resolveMavenLibraryCandidates(
        mavenPath: String,
        originalUrl: String?,
        useChinaMirror: Boolean,
    ): List<String> {
        val cleanPath = mavenPath.replace('\\', '/').trimStart('/')
        val cleanOrig = originalUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanPath.isEmpty()) {
            return cleanOrig?.let { resolveDownloadCandidates(listOf(it), useChinaMirror) } ?: emptyList()
        }

        if (!useChinaMirror) {
            val result = LinkedHashSet<String>()
            cleanOrig?.let { result.add(it) }
            effectiveCreeperHostBase.takeIf { it.isNotEmpty() }?.let { result.add("$it/$cleanPath") }
            return result.toList()
        }

        val result = LinkedHashSet<String>()
        if (cleanOrig != null) {
            prependCustomMirror(result, cleanOrig)
        }

        val isMcOrLoaderArtifact = MC_SPECIFIC_PREFIXES.any { cleanPath.startsWith(it) }
        val directBmcl = effectiveDirectBmclBase.takeIf { it.isNotEmpty() }?.let { "$it/$cleanPath" }
        val bmclMaven = "${bmclapiBase.trimEnd('/')}/maven/$cleanPath"
        val aliyun = effectiveAliyunMavenBase.takeIf { it.isNotEmpty() }?.let { "$it/$cleanPath" }
        val creeperHost = effectiveCreeperHostBase.takeIf { it.isNotEmpty() }?.let { "$it/$cleanPath" }

        if (isMcOrLoaderArtifact) {
            // Direct OpenBMCLAPI node first avoids BMCLAPI short rate limits on 70+ library downloads
            directBmcl?.let { result.add(it) }
            result.add(bmclMaven)
            creeperHost?.let { result.add(it) }
            aliyun?.let { result.add(it) }
        } else {
            // Standard Maven Central libraries (ASM, Guava, Log4j, Gson, etc.) resolve ultra-fast on Aliyun
            aliyun?.let { result.add(it) }
            directBmcl?.let { result.add(it) }
            result.add(bmclMaven)
            creeperHost?.let { result.add(it) }
        }

        if (cleanOrig != null) {
            rewriteToMirror(cleanOrig)?.let { result.add(it) }
            result.add(cleanOrig)
        }
        return result.toList()
    }

    fun quiltInstallerMetaUrls(): List<String> =
        listOf("${quiltMetaBase.trimEnd('/')}/versions/installer")

    /**
     * Resolves an ordered candidate list for arbitrary asset/mod/jar download URLs.
     * When [useChinaMirror] is true, rewritten mirror URLs are tried first, followed by the
     * original upstream URL(s) as automatic fallbacks.
     */
    fun resolveDownloadCandidates(
        originalUrls: List<String>,
        useChinaMirror: Boolean,
    ): List<String> {
        val cleaned = originalUrls.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return emptyList()
        if (!useChinaMirror) return cleaned.distinct()

        val result = LinkedHashSet<String>()
        for (url in cleaned) {
            prependCustomMirror(result, url)
            rewriteToMirror(url)?.let { mirrored ->
                result.add(mirrored)
            }
        }
        // Always include original upstream URLs after mirrors for automatic fallback.
        result.addAll(cleaned)
        return result.toList()
    }

    fun rewriteToMirror(url: String): String? {
        val bmcl = bmclapiBase.trimEnd('/')
        val mcimApi = mcimModrinthApiBase.trimEnd('/')
        val mcimCdn = mcimCdnBase.trimEnd('/')
        val modrinthCdn = modrinthCdnBase.trimEnd('/')
        val modrinthApi = modrinthApiBase.trimEnd('/')
        val forgeMaven = forgeMavenBase.trimEnd('/')
        val neoForgeReleases = "${neoForgeMavenBase.trimEnd('/')}/releases"

        return when {
            url.startsWith("$modrinthCdn/") ->
                "$mcimCdn/${url.removePrefix("$modrinthCdn/")}"
            url.startsWith("$modrinthApi/") ->
                "$mcimApi/${url.removePrefix("$modrinthApi/")}"
            url.startsWith("https://edge.forgecdn.net/") ->
                "$mcimCdn/${url.removePrefix("https://edge.forgecdn.net/")}"
            url.startsWith("https://mediafilez.forgecdn.net/") ->
                "$mcimCdn/${url.removePrefix("https://mediafilez.forgecdn.net/")}"
            url.startsWith("https://piston-meta.mojang.com/") ->
                "$bmcl/${url.removePrefix("https://piston-meta.mojang.com/")}"
            url.startsWith("https://piston-data.mojang.com/") ->
                "$bmcl/${url.removePrefix("https://piston-data.mojang.com/")}"
            url.startsWith("https://launcher.mojang.com/") ->
                "$bmcl/${url.removePrefix("https://launcher.mojang.com/")}"
            url.startsWith("https://launchermeta.mojang.com/") ->
                "$bmcl/${url.removePrefix("https://launchermeta.mojang.com/")}"
            url.startsWith("https://libraries.minecraft.net/") ->
                "$bmcl/maven/${url.removePrefix("https://libraries.minecraft.net/")}"
            url.startsWith("$forgeMaven/") ->
                "$bmcl/maven/${url.removePrefix("$forgeMaven/")}"
            url.startsWith("https://files.minecraftforge.net/maven/") ->
                "$bmcl/maven/${url.removePrefix("https://files.minecraftforge.net/maven/")}"
            url.startsWith("$neoForgeReleases/") ->
                "$bmcl/maven/${url.removePrefix("$neoForgeReleases/")}"
            url.startsWith("https://maven.fabricmc.net/") ->
                "$bmcl/maven/${url.removePrefix("https://maven.fabricmc.net/")}"
            else -> null
        }
    }

    private fun prependCustomMirror(target: MutableSet<String>, upstreamUrl: String) {
        val customPrefix = customMirrorBase.trim().trimEnd('/')
        if ((customPrefix.startsWith("http://") || customPrefix.startsWith("https://")) &&
            !upstreamUrl.startsWith(customPrefix)
        ) {
            target.add("$customPrefix/$upstreamUrl")
        }
    }

    private fun distinctUrls(vararg urls: String?): List<String> =
        urls.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }.distinct()

    companion object {
        const val DEFAULT_MODRINTH_API_BASE = "https://api.modrinth.com/v2"
        const val DEFAULT_MCIM_MODRINTH_API_BASE = "https://mod.mcimirror.top/modrinth/v2"
        const val DEFAULT_MODRINTH_CDN_BASE = "https://cdn.modrinth.com"
        const val DEFAULT_MCIM_CDN_BASE = "https://mod.mcimirror.top"
        const val DEFAULT_PAPER_API_BASE = "https://fill.papermc.io/v3"
        const val DEFAULT_PURPUR_API_BASE = "https://api.purpurmc.org/v2"
        const val DEFAULT_FABRIC_META_BASE = "https://meta.fabricmc.net/v2"
        const val DEFAULT_MOJANG_META_BASE = "https://piston-meta.mojang.com"
        const val DEFAULT_BMCLAPI_BASE = "https://bmclapi2.bangbang93.com"
        const val DEFAULT_DIRECT_BMCL_MAVEN_BASE = "https://mirrors.qlu.edu.cn/bmclapi"
        const val DEFAULT_ALIYUN_MAVEN_BASE = "https://maven.aliyun.com/repository/public"
        const val DEFAULT_CREEPERHOST_MAVEN_BASE = "https://maven.creeperhost.net"
        const val DEFAULT_FORGE_PROMOTIONS_BASE = "https://files.minecraftforge.net"
        const val DEFAULT_FORGE_MAVEN_BASE = "https://maven.minecraftforge.net"
        const val DEFAULT_NEOFORGE_MAVEN_BASE = "https://maven.neoforged.net"
        const val DEFAULT_QUILT_META_BASE = "https://meta.quiltmc.org/v3"

        private val MC_SPECIFIC_PREFIXES = listOf(
            "net/minecraftforge/",
            "net/neoforged/",
            "net/minecraft/",
            "cpw/mods/",
            "de/oceanlabs/",
            "com/mojang/",
        )
    }
}
