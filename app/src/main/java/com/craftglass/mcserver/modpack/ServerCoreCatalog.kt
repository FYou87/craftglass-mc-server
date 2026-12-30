package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ServerCoreOption
import com.craftglass.mcserver.model.ServerLoader
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import java.io.IOException

/**
 * Live catalog fetcher for official & mirrored Minecraft server cores:
 * - Paper (Fill API v3)
 * - Purpur (API v2)
 * - Fabric (direct runnable server launcher jar via Fabric Meta API v2)
 * - Vanilla (Mojang version_manifest_v2 + BMCLAPI mirror)
 * - Forge (promotions_slim + BMCLAPI fallback + Maven/BMCLAPI installer jar)
 * - NeoForge (NeoForged Maven API + BMCLAPI fallback + installer jar)
 * - Quilt (Quilt Meta v3 installer resolver for `.mrpack` packs)
 */
class ServerCoreCatalog(
    private val httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
    private val endpoints: MirrorEndpointResolver = MirrorEndpointResolver(),
) {

    suspend fun fetchCoreOptions(
        loader: ServerLoader,
        useMirror: Boolean = true,
        maxVersions: Int = 12,
    ): Result<List<ServerCoreOption>> = when (loader) {
        ServerLoader.PAPER -> fetchPaperVersions(useMirror, maxVersions)
        ServerLoader.PURPUR -> fetchPurpurVersions(useMirror, maxVersions)
        ServerLoader.FABRIC -> fetchFabricVersions(useMirror, maxVersions)
        ServerLoader.VANILLA -> fetchVanillaVersions(useMirror, maxVersions)
        ServerLoader.FORGE -> fetchForgeVersions(useMirror, maxVersions)
        ServerLoader.NEOFORGE -> fetchNeoForgeVersions(useMirror, maxVersions)
        ServerLoader.QUILT -> fetchFabricVersions(useMirror, maxVersions)
        ServerLoader.CUSTOM -> Result.success(emptyList())
    }

    /**
     * Fetches Paper server builds using PaperMC Fill API v3 (`https://fill.papermc.io/v3`).
     */
    suspend fun fetchPaperVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 12,
    ): Result<List<ServerCoreOption>> = runCatching {
        val projectJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.paperApiUrls("projects/paper", useMirror),
        )
        val root = JsonParser.parseString(projectJson).asJsonObject
        val versionsEl = root.get("versions")
            ?: throw IOException("Paper API response missing 'versions'")

        val rawVersions = mutableListOf<String>()
        when {
            versionsEl.isJsonObject -> {
                for ((_, groupEl) in versionsEl.asJsonObject.entrySet()) {
                    if (groupEl.isJsonArray) {
                        for (v in groupEl.asJsonArray) {
                            if (!v.isJsonNull) rawVersions.add(v.asString)
                        }
                    }
                }
            }
            versionsEl.isJsonArray -> {
                for (v in versionsEl.asJsonArray) {
                    if (!v.isJsonNull) rawVersions.add(v.asString)
                }
            }
        }

        val stableVersions = rawVersions
            .distinct()
            .filter { McVersionUtils.isStableReleaseVersion(it) }
            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)
            .take(maxVersions.coerceAtLeast(1))

        val semaphore = Semaphore(5)
        coroutineScope {
            stableVersions.map { mcVersion ->
                async {
                    semaphore.withPermit {
                        resolvePaperBuild(mcVersion, useMirror).getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun resolvePaperBuild(
        mcVersion: String,
        useMirror: Boolean = true,
    ): Result<ServerCoreOption> = runCatching {
        val buildsJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.paperApiUrls("projects/paper/versions/$mcVersion/builds", useMirror),
        )
        val parsed = JsonParser.parseString(buildsJson)
        val buildsArray = when {
            parsed.isJsonArray -> parsed.asJsonArray
            parsed.isJsonObject && parsed.asJsonObject.has("builds") ->
                parsed.asJsonObject.getAsJsonArray("builds")
            else -> throw IOException("Unexpected Paper builds JSON for $mcVersion")
        }

        val buildObjects = buildsArray.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
        if (buildObjects.isEmpty()) throw IOException("No Paper builds found for $mcVersion")

        // Paper Fill v3 lists newest builds first; prefer STABLE channel when available.
        val chosen = buildObjects.firstOrNull {
            it.optString("channel").equals("STABLE", ignoreCase = true) &&
                extractPaperDownload(it) != null
        } ?: buildObjects.firstOrNull { extractPaperDownload(it) != null }
            ?: throw IOException("No downloadable Paper server artifact for $mcVersion")

        val buildId = chosen.optInt("id", chosen.optInt("build", 0)).toString()
        val (fileName, downloadUrl) = extractPaperDownload(chosen)!!
        ServerCoreOption(
            loader = ServerLoader.PAPER,
            mcVersion = mcVersion,
            buildId = buildId,
            displayName = "Paper $mcVersion (#$buildId)",
            downloadUrl = downloadUrl,
            fileName = fileName,
            requiredJavaVersion = McVersionUtils.detectRequiredJavaVersion(mcVersion),
            isInstaller = false,
        )
    }

    private fun extractPaperDownload(buildObj: com.google.gson.JsonObject): Pair<String, String>? {
        val downloads = buildObj.getAsJsonObject("downloads") ?: return null
        val target = downloads.getAsJsonObject("server:default")
            ?: downloads.getAsJsonObject("application")
            ?: downloads.entrySet().firstOrNull()?.value?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return null
        val url = target.optString("url")
        val name = target.optString("name")
        if (url.isEmpty() || name.isEmpty()) return null
        return name to url
    }

    /**
     * Fetches Purpur server builds from PurpurMC API v2 (`https://api.purpurmc.org/v2/purpur`).
     */
    suspend fun fetchPurpurVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 12,
    ): Result<List<ServerCoreOption>> = runCatching {
        val json = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.purpurApiUrls("purpur", useMirror),
        )
        val root = JsonParser.parseString(json).asJsonObject
        val versions = root.optStringList("versions")
            .filter { McVersionUtils.isStableReleaseVersion(it) }
            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)
            .take(maxVersions.coerceAtLeast(1))

        val semaphore = Semaphore(5)
        coroutineScope {
            versions.map { mcVersion ->
                async {
                    semaphore.withPermit {
                        resolvePurpurBuild(mcVersion, useMirror).getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun resolvePurpurBuild(
        mcVersion: String,
        useMirror: Boolean = true,
    ): Result<ServerCoreOption> = runCatching {
        val json = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.purpurApiUrls("purpur/$mcVersion", useMirror),
        )
        val root = JsonParser.parseString(json).asJsonObject
        val buildsObj = root.getAsJsonObject("builds")
        val latestBuild = buildsObj?.optString("latest")?.takeIf { it.isNotEmpty() } ?: "latest"
        val downloadUrl = "${endpoints.purpurApiBase.trimEnd('/')}/purpur/$mcVersion/$latestBuild/download"
        ServerCoreOption(
            loader = ServerLoader.PURPUR,
            mcVersion = mcVersion,
            buildId = latestBuild,
            displayName = "Purpur $mcVersion (#$latestBuild)",
            downloadUrl = downloadUrl,
            fileName = "purpur-$mcVersion-$latestBuild.jar",
            requiredJavaVersion = McVersionUtils.detectRequiredJavaVersion(mcVersion),
            isInstaller = false,
        )
    }

    /**
     * Fetches Fabric runnable server launcher jars directly from Fabric Meta API v2.
     */
    suspend fun fetchFabricVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 15,
    ): Result<List<ServerCoreOption>> = runCatching {
        val (gameJson, loaderJson, installerJson) = coroutineScope {
            val g = async {
                HttpHelper.getStringWithFallback(httpClient, endpoints.fabricMetaUrls("versions/game", useMirror))
            }
            val l = async {
                HttpHelper.getStringWithFallback(httpClient, endpoints.fabricMetaUrls("versions/loader", useMirror))
            }
            val i = async {
                HttpHelper.getStringWithFallback(httpClient, endpoints.fabricMetaUrls("versions/installer", useMirror))
            }
            Triple(g.await(), l.await(), i.await())
        }

        val gameVersions = parseFabricVersionsList(gameJson, stableOnly = true)
            .filter { McVersionUtils.isStableReleaseVersion(it) }
            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)
            .take(maxVersions.coerceAtLeast(1))

        val latestLoader = parseFabricVersionsList(loaderJson, stableOnly = true).firstOrNull()
            ?: parseFabricVersionsList(loaderJson, stableOnly = false).firstOrNull()
            ?: throw IOException("No Fabric loader version available")

        val latestInstaller = parseFabricVersionsList(installerJson, stableOnly = true).firstOrNull()
            ?: parseFabricVersionsList(installerJson, stableOnly = false).firstOrNull()
            ?: throw IOException("No Fabric installer version available")

        gameVersions.map { mcVersion ->
            val jarUrl = endpoints.fabricMetaUrls(
                "versions/loader/$mcVersion/$latestLoader/$latestInstaller/server/jar",
                useChinaMirror = false,
            ).first()
            ServerCoreOption(
                loader = ServerLoader.FABRIC,
                mcVersion = mcVersion,
                buildId = latestLoader,
                displayName = "Fabric $mcVersion (Loader $latestLoader)",
                downloadUrl = jarUrl,
                fileName = "fabric-server-mc.$mcVersion-loader.$latestLoader-launcher.$latestInstaller.jar",
                requiredJavaVersion = McVersionUtils.detectRequiredJavaVersion(mcVersion),
                isInstaller = false,
            )
        }
    }

    /**
     * Resolves a direct runnable Fabric server jar URL for a specific MC + Fabric loader version.
     */
    suspend fun resolveFabricServerJarUrl(
        mcVersion: String,
        fabricLoaderVersion: String,
        useMirror: Boolean = true,
    ): String {
        val installerJson = HttpHelper.getStringWithFallback(
            httpClient,
            endpoints.fabricMetaUrls("versions/installer", useMirror),
        )
        val latestInstaller = parseFabricVersionsList(installerJson, stableOnly = true).firstOrNull()
            ?: parseFabricVersionsList(installerJson, stableOnly = false).firstOrNull()
            ?: "1.0.1"
        return endpoints.fabricMetaUrls(
            "versions/loader/$mcVersion/$fabricLoaderVersion/$latestInstaller/server/jar",
            useChinaMirror = false,
        ).first()
    }

    private fun parseFabricVersionsList(json: String, stableOnly: Boolean): List<String> {
        val array = JsonParser.parseString(json).asJsonArray
        val list = ArrayList<String>()
        for (el in array) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            if (stableOnly && !obj.optBoolean("stable", false)) continue
            val ver = obj.optString("version")
            if (ver.isNotEmpty()) list.add(ver)
        }
        return list
    }

    /**
     * Fetches official Mojang Vanilla release server jars (with BMCLAPI mirror + fallback).
     */
    suspend fun fetchVanillaVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 12,
    ): Result<List<ServerCoreOption>> = runCatching {
        val manifestJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.mojangManifestUrls(useMirror),
        )
        val root = JsonParser.parseString(manifestJson).asJsonObject
        val versionsArr = root.getAsJsonArray("versions")
            ?: throw IOException("Mojang manifest missing 'versions'")

        val releases = versionsArr
            .mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
            .filter { it.optString("type").equals("release", ignoreCase = true) }
            .map { it.optString("id") to it.optString("url") }
            .filter { (id, url) -> id.isNotEmpty() && url.isNotEmpty() }
            .sortedWith { a, b -> McVersionUtils.VERSION_DESC_COMPARATOR.compare(a.first, b.first) }
            .take(maxVersions.coerceAtLeast(1))

        val semaphore = Semaphore(5)
        coroutineScope {
            releases.map { (mcVersion, detailUrl) ->
                async {
                    semaphore.withPermit {
                        resolveVanillaDetail(mcVersion, detailUrl, useMirror).getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun resolveVanillaServerJarUrl(
        mcVersion: String,
        useMirror: Boolean = true,
    ): String = resolveVanillaVersionDownloads(mcVersion, useMirror).serverUrl

    /**
     * Resolves Mojang Vanilla server JAR and (when available) server mappings URLs + SHA-1 hashes
     * using BMCLAPI -> Mojang fallback. Used both by Vanilla installs and Forge/NeoForge pre-hydration.
     */
    suspend fun resolveVanillaVersionDownloads(
        mcVersion: String,
        useMirror: Boolean = true,
    ): VanillaVersionDownloads {
        val manifestJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.mojangManifestUrls(useMirror),
        )
        val root = JsonParser.parseString(manifestJson).asJsonObject
        val versionsArr = root.getAsJsonArray("versions")
            ?: throw IOException("Mojang manifest missing 'versions'")

        val targetUrl = versionsArr
            .mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
            .firstOrNull { it.optString("id") == mcVersion }
            ?.optString("url")
            ?.takeIf { it.isNotEmpty() }
            ?: throw IOException("Minecraft version $mcVersion not found in Mojang manifest")

        val detailJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.resolveDownloadCandidates(listOf(targetUrl), useMirror),
        )
        val detailRoot = JsonParser.parseString(detailJson).asJsonObject
        val downloads = detailRoot.getAsJsonObject("downloads")
            ?: throw IOException("Vanilla version $mcVersion missing 'downloads'")
        val server = downloads.getAsJsonObject("server")
            ?: throw IOException("Vanilla version $mcVersion has no server download")
        val serverUrl = server.optString("url")
        if (serverUrl.isEmpty()) throw IOException("Vanilla server URL empty for $mcVersion")

        val mappings = downloads.getAsJsonObject("server_mappings")
        return VanillaVersionDownloads(
            mcVersion = mcVersion,
            serverUrl = serverUrl,
            serverSha1 = server.optNullableString("sha1"),
            serverSize = server.optLong("size", 0L),
            serverMappingsUrl = mappings?.optNullableString("url"),
            serverMappingsSha1 = mappings?.optNullableString("sha1"),
            serverMappingsSize = mappings?.optLong("size", 0L) ?: 0L,
        )
    }

    private suspend fun resolveVanillaDetail(
        mcVersion: String,
        detailUrl: String,
        useMirror: Boolean,
    ): Result<ServerCoreOption> = runCatching {
        val detailJson = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.resolveDownloadCandidates(listOf(detailUrl), useMirror),
        )
        val root = JsonParser.parseString(detailJson).asJsonObject
        val downloads = root.getAsJsonObject("downloads")
            ?: throw IOException("Vanilla version $mcVersion missing 'downloads'")
        val server = downloads.getAsJsonObject("server")
            ?: throw IOException("Vanilla version $mcVersion has no server download")
        val serverUrl = server.optString("url")
        if (serverUrl.isEmpty()) throw IOException("Vanilla server URL empty for $mcVersion")

        val manifestJava = root.getAsJsonObject("javaVersion")?.optInt("majorVersion", 0) ?: 0
        val requiredJava = if (manifestJava > 0) {
            if (manifestJava <= 17) 17 else 21
        } else {
            McVersionUtils.detectRequiredJavaVersion(mcVersion)
        }

        ServerCoreOption(
            loader = ServerLoader.VANILLA,
            mcVersion = mcVersion,
            buildId = "release",
            displayName = "Vanilla $mcVersion",
            downloadUrl = serverUrl,
            fileName = "vanilla-server-$mcVersion.jar",
            requiredJavaVersion = requiredJava,
            isInstaller = false,
        )
    }

    /**
     * Fetches Forge server installers from Forge promotions API with BMCLAPI fallback.
     */
    suspend fun fetchForgeVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 15,
    ): Result<List<ServerCoreOption>> = runCatching {
        val promosResult = runCatching {
            val promosJson = HttpHelper.getStringWithFallback(
                httpClient = httpClient,
                urls = endpoints.forgePromotionsUrls(useMirror),
            )
            parseForgePromotions(promosJson, maxVersions)
        }
        if (promosResult.isSuccess && promosResult.getOrThrow().isNotEmpty()) {
            return@runCatching promosResult.getOrThrow()
        }
        if (useMirror) {
            val bmclFallback = fetchForgeFromBmclapiFallback(maxVersions)
            if (bmclFallback.isNotEmpty()) return@runCatching bmclFallback
        }
        throw promosResult.exceptionOrNull() ?: IOException("No Forge versions available")
    }

    internal fun parseForgePromotions(promosJson: String, maxVersions: Int): List<ServerCoreOption> {
        val root = JsonParser.parseString(promosJson).asJsonObject
        val promos = root.getAsJsonObject("promos")
            ?: throw IOException("Forge promotions JSON missing 'promos'")

        val recommended = LinkedHashMap<String, String>()
        val latest = LinkedHashMap<String, String>()
        for ((key, valueEl) in promos.entrySet()) {
            if (valueEl.isJsonNull) continue
            val forgeVer = valueEl.asString.trim()
            if (forgeVer.isEmpty()) continue
            when {
                key.endsWith("-recommended") -> {
                    recommended[key.removeSuffix("-recommended")] = forgeVer
                }
                key.endsWith("-latest") -> {
                    latest[key.removeSuffix("-latest")] = forgeVer
                }
            }
        }

        val limit = maxVersions.coerceAtLeast(1)
        val sortedAllMc = (recommended.keys + latest.keys)
            .distinct()
            .filter { mc ->
                McVersionUtils.isStableReleaseVersion(mc) && isModernForgeMcVersion(mc)
            }
            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)

        val selectedMc = sortedAllMc.take(limit).toMutableList()
        if (limit >= 6) {
            val missingLts = FORGE_PINNED_LTS_VERSIONS.filter { lts ->
                lts in sortedAllMc && lts !in selectedMc
            }
            if (missingLts.isNotEmpty()) {
                val keepCount = (limit - missingLts.size).coerceAtLeast(1)
                val trimmed = selectedMc.take(keepCount) + missingLts
                selectedMc.clear()
                selectedMc.addAll(trimmed.distinct().sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR))
            }
        }

        return selectedMc.mapNotNull { mc ->
            val forgeVer = recommended[mc] ?: latest[mc] ?: return@mapNotNull null
            buildForgeCoreOption(mc, forgeVer)
        }
    }

    private suspend fun fetchForgeFromBmclapiFallback(maxVersions: Int): List<ServerCoreOption> = coroutineScope {
        val semaphore = Semaphore(4)
        CURATED_FORGE_MC_VERSIONS.take(maxVersions).map { mc ->
            async {
                semaphore.withPermit {
                    runCatching {
                        val json = HttpHelper.getStringWithFallback(
                            httpClient,
                            listOf(endpoints.forgeMcListMirrorUrl(mc)),
                        )
                        val arr = JsonParser.parseString(json).asJsonArray
                        val best = arr
                            .mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
                            .maxByOrNull { it.optInt("build", 0) }
                        val forgeVer = best?.optString("version")?.takeIf { it.isNotEmpty() }
                            ?: return@runCatching null
                        buildForgeCoreOption(mc, forgeVer)
                    }.getOrNull()
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun buildForgeCoreOption(mcVersion: String, forgeVersion: String): ServerCoreOption {
        val canonicalUrl = endpoints.forgeInstallerUrls(mcVersion, forgeVersion, useChinaMirror = false).first()
        return ServerCoreOption(
            loader = ServerLoader.FORGE,
            mcVersion = mcVersion,
            buildId = forgeVersion,
            displayName = "Forge $mcVersion ($forgeVersion)",
            downloadUrl = canonicalUrl,
            fileName = "forge-$mcVersion-$forgeVersion-installer.jar",
            requiredJavaVersion = McVersionUtils.detectRequiredJavaVersion(mcVersion),
            isInstaller = true,
        )
    }

    /**
     * Fetches NeoForge server installers from NeoForged Maven API with BMCLAPI fallback.
     */
    suspend fun fetchNeoForgeVersions(
        useMirror: Boolean = true,
        maxVersions: Int = 15,
    ): Result<List<ServerCoreOption>> = runCatching {
        val mavenResult = runCatching {
            val json = HttpHelper.getStringWithFallback(
                httpClient = httpClient,
                urls = endpoints.neoForgeVersionsUrls(useMirror),
            )
            parseNeoForgeMavenVersions(json, maxVersions)
        }
        if (mavenResult.isSuccess && mavenResult.getOrThrow().isNotEmpty()) {
            return@runCatching mavenResult.getOrThrow()
        }
        if (useMirror) {
            val bmclFallback = fetchNeoForgeFromBmclapiFallback(maxVersions)
            if (bmclFallback.isNotEmpty()) return@runCatching bmclFallback
        }
        throw mavenResult.exceptionOrNull() ?: IOException("No NeoForge versions available")
    }

    internal fun parseNeoForgeMavenVersions(json: String, maxVersions: Int): List<ServerCoreOption> {
        val root = JsonParser.parseString(json).asJsonObject
        val versions = root.optStringList("versions")
        if (versions.isEmpty()) return emptyList()

        val grouped = LinkedHashMap<String, MutableList<String>>()
        for (v in versions) {
            val mc = McVersionUtils.mcVersionFromNeoForgeVersion(v) ?: continue
            grouped.getOrPut(mc) { mutableListOf() }.add(v)
        }

        val sortedMc = grouped.keys
            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)
            .take(maxVersions.coerceAtLeast(1))

        return sortedMc.mapNotNull { mc ->
            val candidates = grouped[mc].orEmpty()
            val stable = candidates.filterNot { it.contains("-beta", ignoreCase = true) || it.contains("-alpha", ignoreCase = true) }
            val chosen = (if (stable.isNotEmpty()) stable else candidates).lastOrNull() ?: return@mapNotNull null
            buildNeoForgeCoreOption(mc, chosen)
        }
    }

    private suspend fun fetchNeoForgeFromBmclapiFallback(maxVersions: Int): List<ServerCoreOption> = coroutineScope {
        val semaphore = Semaphore(4)
        CURATED_NEOFORGE_MC_VERSIONS.take(maxVersions).map { mc ->
            async {
                semaphore.withPermit {
                    runCatching {
                        val json = HttpHelper.getStringWithFallback(
                            httpClient,
                            listOf(endpoints.neoForgeMcListMirrorUrl(mc)),
                        )
                        val arr = JsonParser.parseString(json).asJsonArray
                        val versions = arr
                            .mapNotNull { if (it.isJsonObject) it.asJsonObject.optString("version") else null }
                            .filter { it.isNotEmpty() }
                            .sortedWith(McVersionUtils.VERSION_DESC_COMPARATOR)
                        val chosen = versions.firstOrNull() ?: return@runCatching null
                        buildNeoForgeCoreOption(mc, chosen)
                    }.getOrNull()
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun buildNeoForgeCoreOption(mcVersion: String, neoForgeVersion: String): ServerCoreOption {
        val canonicalUrl = endpoints.neoForgeInstallerUrls(neoForgeVersion, useChinaMirror = false).first()
        return ServerCoreOption(
            loader = ServerLoader.NEOFORGE,
            mcVersion = mcVersion,
            buildId = neoForgeVersion,
            displayName = "NeoForge $mcVersion ($neoForgeVersion)",
            downloadUrl = canonicalUrl,
            fileName = "neoforge-$neoForgeVersion-installer.jar",
            requiredJavaVersion = McVersionUtils.detectRequiredJavaVersion(mcVersion),
            isInstaller = true,
        )
    }

    /**
     * Resolves the latest Quilt server installer jar URL from Quilt Meta v3.
     */
    suspend fun resolveQuiltInstallerUrl(): String {
        val json = HttpHelper.getStringWithFallback(
            httpClient = httpClient,
            urls = endpoints.quiltInstallerMetaUrls(),
        )
        val arr = JsonParser.parseString(json).asJsonArray
        val first = arr.firstOrNull { it.isJsonObject }?.asJsonObject
            ?: throw IOException("No Quilt installer available")
        val url = first.optString("url")
        if (url.isEmpty()) throw IOException("Quilt installer metadata missing 'url'")
        return url
    }

    private fun isModernForgeMcVersion(mcVersion: String): Boolean {
        val parts = McVersionUtils.parseNumericVersionParts(mcVersion)
        val major = parts.getOrElse(0) { 0 }
        val minor = parts.getOrElse(1) { 0 }
        return major >= 2 || (major == 1 && minor >= 16)
    }

    companion object {
        private val CURATED_FORGE_MC_VERSIONS = listOf(
            "1.21.4", "1.21.3", "1.21.1", "1.21", "1.20.6",
            "1.20.4", "1.20.1", "1.19.4", "1.19.2", "1.18.2", "1.16.5",
        )
        private val FORGE_PINNED_LTS_VERSIONS = listOf("1.20.1", "1.19.2")
        private val CURATED_NEOFORGE_MC_VERSIONS = listOf(
            "1.21.4", "1.21.3", "1.21.1", "1.21", "1.20.6", "1.20.4",
        )
    }
}

data class VanillaVersionDownloads(
    val mcVersion: String,
    val serverUrl: String,
    val serverSha1: String? = null,
    val serverSize: Long = 0L,
    val serverMappingsUrl: String? = null,
    val serverMappingsSha1: String? = null,
    val serverMappingsSize: Long = 0L,
)
