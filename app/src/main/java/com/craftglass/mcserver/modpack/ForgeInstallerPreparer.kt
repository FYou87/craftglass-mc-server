package com.craftglass.mcserver.modpack

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

data class PreparedInstaller(
    val installerJar: File,
    val offlineReady: Boolean,
    val preDownloadedLibraries: Int,
)

internal data class InstallerLibraryArtifact(
    val mavenPath: String,
    val url: String,
    val sha1: String?,
    val size: Long,
)

/**
 * Pre-hydrates Forge (1.17+ / 1.18.2 / 1.19.2 / 1.20.1 / 1.21.x) and NeoForge (1.20.1 / 1.21.x)
 * server installers before executing `java -jar <installer> --installServer`:
 *
 * 1. Parses `install_profile.json` and `version.json` inside the installer JAR.
 * 2. Downloads Mojang `server.jar` and `server_mappings.txt` (`MOJMAPS`) via BMCLAPI -> Mojang.
 * 3. Pre-downloads all required processor & runtime libraries into `workDir/libraries/` in parallel
 *    via multi-mirror fallback (Aliyun Maven + direct OpenBMCLAPI + BMCLAPI + CreeperHost + Official)
 *    with SHA-1 verification and live progress callbacks.
 * 4. Produces a patched copy of the installer JAR with `mirrorList` cleared, `DOWNLOAD_MOJMAPS`
 *    stripped (when `MOJMAPS` was pre-downloaded), and library URLs mirrored so `--installServer`
 *    executes locally with ZERO network calls to `maven.minecraftforge.net`, `libraries.minecraft.net`,
 *    or `launchermeta.mojang.com`.
 */
class ForgeInstallerPreparer(
    private val httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
    private val endpoints: MirrorEndpointResolver = MirrorEndpointResolver(),
    private val coreCatalog: ServerCoreCatalog = ServerCoreCatalog(httpClient, endpoints),
    private val mrpackParser: MrpackParser = MrpackParser(),
) {

    suspend fun prepareForOfflineInstall(
        installerJar: File,
        serverDir: File,
        tempDir: File,
        useMirror: Boolean,
        onProgress: ((message: String, completed: Int, total: Int, bytesDownloaded: Long, totalBytes: Long) -> Unit)? = null,
    ): PreparedInstaller = withContext(Dispatchers.IO) {
        val parsedProfile = readInstallerMetadata(installerJar)
            ?: return@withContext PreparedInstaller(
                installerJar = installerJar,
                offlineReady = false,
                preDownloadedLibraries = 0,
            )

        val librariesDir = File(serverDir, "libraries").apply { mkdirs() }
        val mcVersion = parsedProfile.minecraftVersion
        var mojmapsPreDownloaded = false
        var allAssetsSucceeded = true

        // 1. Pre-download Mojang server.jar and (if referenced in data.MOJMAPS) server_mappings.txt
        val extraVanillaSteps = when {
            mcVersion.isEmpty() -> 0
            !parsedProfile.mojmapsServerCoord.isNullOrBlank() && !parsedProfile.requiresMojmapsSanitize -> 2
            else -> 1
        }
        val totalPlannedSteps = parsedProfile.libraries.size + extraVanillaSteps
        val totalPlannedBytes = parsedProfile.libraries.sumOf { it.size.coerceAtLeast(0L) }
        val completedCounter = AtomicInteger(0)
        val bytesCounter = AtomicLong(0L)

        if (mcVersion.isNotEmpty()) {
            onProgress?.invoke(
                "正在获取 Minecraft $mcVersion 原版服务端与映射表…",
                0,
                totalPlannedSteps,
                0L,
                totalPlannedBytes,
            )
            val vanillaDownloads = runCatching {
                coreCatalog.resolveVanillaVersionDownloads(mcVersion, useMirror)
            }.getOrNull()

            if (vanillaDownloads != null) {
                val serverJarDest = resolveServerJarDestination(
                    serverDir = serverDir,
                    serverJarPathTemplate = parsedProfile.serverJarPath,
                    mcVersion = mcVersion,
                )
                val srvCandidates = endpoints.resolveDownloadCandidates(
                    listOf(vanillaDownloads.serverUrl),
                    useMirror,
                )
                val srvResult = runCatching {
                    HttpHelper.downloadFileWithFallback(
                        httpClient = httpClient,
                        urls = srvCandidates,
                        destination = serverJarDest,
                        expectedSha1 = vanillaDownloads.serverSha1,
                        maxRetries = 3,
                    )
                }
                if (srvResult.isSuccess) {
                    bytesCounter.addAndGet(serverJarDest.length())
                    val done = completedCounter.incrementAndGet()
                    onProgress?.invoke(
                        "已缓存原版服务端 ($done/$totalPlannedSteps)…",
                        done,
                        totalPlannedSteps,
                        bytesCounter.get(),
                        totalPlannedBytes + vanillaDownloads.serverSize,
                    )
                } else {
                    allAssetsSucceeded = false
                }

                val mojmapsCoord = parsedProfile.mojmapsServerCoord
                val mappingsUrl = vanillaDownloads.serverMappingsUrl
                // Only pre-download raw Proguard server_mappings.txt when the installer does NOT
                // require `--sanitize` / `@tsrg` conversion (Forge 1.20.6+/1.21.x needs installertools
                // DOWNLOAD_MOJMAPS --sanitize to convert Proguard mappings into sanitized TSRG).
                if (!parsedProfile.requiresMojmapsSanitize &&
                    !mojmapsCoord.isNullOrBlank() &&
                    !mappingsUrl.isNullOrBlank()
                ) {
                    val mojmapsRelPath = parseMavenCoordinateToPath(mojmapsCoord)
                    if (mojmapsRelPath != null) {
                        val mojmapsDest = mrpackParser.resolveSafePath(librariesDir, mojmapsRelPath)
                        val mapCandidates = endpoints.resolveDownloadCandidates(
                            listOf(mappingsUrl),
                            useMirror,
                        )
                        val mapResult = runCatching {
                            HttpHelper.downloadFileWithFallback(
                                httpClient = httpClient,
                                urls = mapCandidates,
                                destination = mojmapsDest,
                                expectedSha1 = vanillaDownloads.serverMappingsSha1,
                                maxRetries = 3,
                            )
                        }
                        if (mapResult.isSuccess && mojmapsDest.isFile && mojmapsDest.length() > 0L) {
                            mojmapsPreDownloaded = true
                            bytesCounter.addAndGet(mojmapsDest.length())
                            val done = completedCounter.incrementAndGet()
                            onProgress?.invoke(
                                "已缓存官方混淆映射表 ($done/$totalPlannedSteps)…",
                                done,
                                totalPlannedSteps,
                                bytesCounter.get(),
                                totalPlannedBytes + vanillaDownloads.serverSize,
                            )
                        } else {
                            allAssetsSucceeded = false
                        }
                    }
                }
            } else {
                allAssetsSucceeded = false
            }
        }

        // 2. Pre-download all Forge/NeoForge installer & runtime libraries in parallel
        val libs = parsedProfile.libraries
        val preDownloadedLibCount = AtomicInteger(0)
        val failedLibCount = AtomicInteger(0)
        val semaphore = Semaphore(LIB_DOWNLOAD_CONCURRENCY)

        coroutineScope {
            libs.map { lib ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        val targetFile = mrpackParser.resolveSafePath(librariesDir, lib.mavenPath)
                        val candidates = endpoints.resolveMavenLibraryCandidates(
                            mavenPath = lib.mavenPath,
                            originalUrl = lib.url,
                            useChinaMirror = useMirror,
                        )
                        if (candidates.isEmpty()) {
                            failedLibCount.incrementAndGet()
                            return@withPermit
                        }
                        var lastRead = 0L
                        val dlResult = runCatching {
                            HttpHelper.downloadFileWithFallback(
                                httpClient = httpClient,
                                urls = candidates,
                                destination = targetFile,
                                expectedSha1 = lib.sha1,
                                maxRetries = 3,
                                onProgress = { read, _ ->
                                    val delta = (read - lastRead).coerceAtLeast(0L)
                                    lastRead = read
                                    if (delta > 0L) bytesCounter.addAndGet(delta)
                                },
                            )
                        }
                        if (dlResult.isSuccess) {
                            preDownloadedLibCount.incrementAndGet()
                        } else {
                            failedLibCount.incrementAndGet()
                        }
                        val done = completedCounter.incrementAndGet()
                        onProgress?.invoke(
                            "正在预下载核心依赖库 ($done/$totalPlannedSteps)…",
                            done,
                            totalPlannedSteps,
                            bytesCounter.get(),
                            totalPlannedBytes,
                        )
                    }
                }
            }.awaitAll()
        }

        if (failedLibCount.get() > 0) {
            allAssetsSucceeded = false
        }

        // 3. Create patched copy of installer JAR with mirrorList cleared, DOWNLOAD_MOJMAPS stripped
        //    (when MOJMAPS was pre-downloaded), and library URLs mirrored as fallback.
        val patchedJar = File(tempDir, "patched-${installerJar.name}")
        val patchResult = runCatching {
            createPatchedInstallerJar(
                sourceJar = installerJar,
                destJar = patchedJar,
                stripDownloadMojmaps = mojmapsPreDownloaded,
                rewriteMirrorUrls = useMirror,
            )
            patchedJar
        }

        PreparedInstaller(
            installerJar = patchResult.getOrDefault(installerJar),
            offlineReady = allAssetsSucceeded && !parsedProfile.requiresMojmapsSanitize && patchResult.isSuccess,
            preDownloadedLibraries = preDownloadedLibCount.get(),
        )
    }

    internal data class ParsedInstallerMetadata(
        val minecraftVersion: String,
        val serverJarPath: String?,
        val mojmapsServerCoord: String?,
        val requiresMojmapsSanitize: Boolean,
        val libraries: List<InstallerLibraryArtifact>,
    )

    internal fun readInstallerMetadata(installerJar: File): ParsedInstallerMetadata? {
        if (!installerJar.isFile) return null
        return runCatching {
            ZipFile(installerJar).use { zip ->
                val profileEntry = zip.getEntry(INSTALL_PROFILE_ENTRY) ?: return@use null
                val profileText = zip.getInputStream(profileEntry)
                    .bufferedReader(StandardCharsets.UTF_8)
                    .use { it.readText() }
                val profileObj = JsonParser.parseString(profileText).asJsonObject

                val versionObj = zip.getEntry(VERSION_JSON_ENTRY)?.let { ve ->
                    val vText = zip.getInputStream(ve)
                        .bufferedReader(StandardCharsets.UTF_8)
                        .use { it.readText() }
                    runCatching { JsonParser.parseString(vText).asJsonObject }.getOrNull()
                }

                val mcVersion = profileObj.optString("minecraft")
                val serverJarPath = profileObj.optNullableString("serverJarPath")
                val mojmapsCoord = profileObj.getAsJsonObject("data")
                    ?.getAsJsonObject("MOJMAPS")
                    ?.optNullableString("server")
                val requiresSanitize = detectRequiresMojmapsSanitize(profileObj, mojmapsCoord)

                val libMap = LinkedHashMap<String, InstallerLibraryArtifact>()
                collectLibraries(profileObj.getAsJsonArray("libraries"), libMap)
                collectLibraries(versionObj?.getAsJsonArray("libraries"), libMap)

                ParsedInstallerMetadata(
                    minecraftVersion = mcVersion,
                    serverJarPath = serverJarPath,
                    mojmapsServerCoord = mojmapsCoord,
                    requiresMojmapsSanitize = requiresSanitize,
                    libraries = libMap.values.toList(),
                )
            }
        }.getOrNull()
    }

    internal fun detectRequiresMojmapsSanitize(
        profileObj: JsonObject,
        mojmapsCoord: String?,
    ): Boolean {
        if (!mojmapsCoord.isNullOrBlank()) {
            val lowerCoord = mojmapsCoord.trim().lowercase()
            if (lowerCoord.endsWith("@tsrg]") || lowerCoord.endsWith("@tsrg") || lowerCoord.contains("@tsrg")) {
                return true
            }
        }
        val processors = profileObj.getAsJsonArray("processors") ?: return false
        for (el in processors) {
            if (!el.isJsonObject) continue
            val args = el.asJsonObject.optStringList("args")
            val isMojmaps = args.any { it.equals("DOWNLOAD_MOJMAPS", ignoreCase = true) }
            if (isMojmaps && args.any { it.equals("--sanitize", ignoreCase = true) }) {
                return true
            }
        }
        return false
    }

    private fun collectLibraries(
        librariesArray: JsonArray?,
        out: MutableMap<String, InstallerLibraryArtifact>,
    ) {
        if (librariesArray == null) return
        for (el in librariesArray) {
            if (!el.isJsonObject) continue
            val libObj = el.asJsonObject
            val artifact = libObj.getAsJsonObject("downloads")?.getAsJsonObject("artifact")
            if (artifact != null) {
                val path = artifact.optString("path").replace('\\', '/').trimStart('/')
                val url = artifact.optString("url").trim()
                if (path.isNotEmpty() && url.isNotEmpty()) {
                    out.putIfAbsent(
                        path,
                        InstallerLibraryArtifact(
                            mavenPath = path,
                            url = url,
                            sha1 = artifact.optNullableString("sha1"),
                            size = artifact.optLong("size", 0L),
                        ),
                    )
                }
            } else {
                // Legacy Forge library format: { "name": "group:artifact:ver", "url": "https://..." }
                val name = libObj.optString("name")
                val repoUrl = libObj.optString("url").trimEnd('/')
                val path = parseMavenCoordinateToPath(name)
                if (path != null && repoUrl.isNotEmpty()) {
                    out.putIfAbsent(
                        path,
                        InstallerLibraryArtifact(
                            mavenPath = path,
                            url = "$repoUrl/$path",
                            sha1 = null,
                            size = 0L,
                        ),
                    )
                }
            }
        }
    }

    internal fun createPatchedInstallerJar(
        sourceJar: File,
        destJar: File,
        stripDownloadMojmaps: Boolean,
        rewriteMirrorUrls: Boolean,
    ) {
        destJar.parentFile?.mkdirs()
        ZipFile(sourceJar).use { zin ->
            ZipOutputStream(FileOutputStream(destJar)).use { zout ->
                val entries = zin.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name.replace('\\', '/')
                    if (isJarSignatureFile(name)) continue

                    val outEntry = ZipEntry(name)
                    zout.putNextEntry(outEntry)
                    if (!entry.isDirectory) {
                        val rawBytes = zin.getInputStream(entry).use { it.readBytes() }
                        val finalBytes = when (name) {
                            INSTALL_PROFILE_ENTRY -> patchInstallProfileJson(
                                rawJson = String(rawBytes, StandardCharsets.UTF_8),
                                stripDownloadMojmaps = stripDownloadMojmaps,
                                rewriteMirrorUrls = rewriteMirrorUrls,
                            ).toByteArray(StandardCharsets.UTF_8)

                            VERSION_JSON_ENTRY -> if (rewriteMirrorUrls) {
                                patchVersionJson(String(rawBytes, StandardCharsets.UTF_8))
                                    .toByteArray(StandardCharsets.UTF_8)
                            } else {
                                rawBytes
                            }

                            else -> rawBytes
                        }
                        zout.write(finalBytes)
                    }
                    zout.closeEntry()
                }
            }
        }
    }

    internal fun patchInstallProfileJson(
        rawJson: String,
        stripDownloadMojmaps: Boolean,
        rewriteMirrorUrls: Boolean,
    ): String {
        val root = JsonParser.parseString(rawJson).asJsonObject
        // Remove mirrorList cleanly so Forge/NeoForge does not fetch files.minecraftforge.net/mirrors-2.0.json
        // nor emit a spurious MalformedURLException on an empty string.
        root.remove("mirrorList")

        if (root.has("processors") && root.get("processors").isJsonArray) {
            val filtered = JsonArray()
            for (el in root.getAsJsonArray("processors")) {
                if (!el.isJsonObject) {
                    filtered.add(el)
                    continue
                }
                val proc = el.asJsonObject
                if (stripDownloadMojmaps) {
                    val args = proc.optStringList("args")
                    val isDownloadMojmaps = args.any { it.equals("DOWNLOAD_MOJMAPS", ignoreCase = true) }
                    if (isDownloadMojmaps) {
                        continue
                    }
                }
                // Strip x86 zlib-dependent post-zip SHA-1 checks (`outputs`): Android 12+ /system/lib64/libz.so
                // uses Chromium/NEON SIMD DEFLATE producing valid JARs whose compressed bytes differ from x86 zlib.
                // Forge/NeoForge still runs the processor normally and still fails on any non-zero exit/exception.
                proc.remove("outputs")
                filtered.add(proc)
            }
            root.add("processors", filtered)
        }

        if (rewriteMirrorUrls) {
            rewriteLibrariesUrlsInJson(root.getAsJsonArray("libraries"))
        }
        return root.toString()
    }

    internal fun patchVersionJson(rawJson: String): String {
        val root = JsonParser.parseString(rawJson).asJsonObject
        rewriteLibrariesUrlsInJson(root.getAsJsonArray("libraries"))
        return root.toString()
    }

    private fun rewriteLibrariesUrlsInJson(libraries: JsonArray?) {
        if (libraries == null) return
        for (el in libraries) {
            if (!el.isJsonObject) continue
            val lib = el.asJsonObject
            val artifact = lib.getAsJsonObject("downloads")?.getAsJsonObject("artifact") ?: continue
            val url = artifact.optString("url")
            val path = artifact.optString("path")
            if (url.isNotEmpty() && path.isNotEmpty()) {
                val mirrorUrl = endpoints.resolveMavenLibraryCandidates(path, url, useChinaMirror = true)
                    .firstOrNull()
                if (!mirrorUrl.isNullOrBlank()) {
                    artifact.addProperty("url", mirrorUrl)
                }
            }
        }
    }

    internal fun resolveServerJarDestination(
        serverDir: File,
        serverJarPathTemplate: String?,
        mcVersion: String,
    ): File {
        val template = serverJarPathTemplate?.trim().orEmpty()
        if (template.isEmpty()) {
            return mrpackParser.resolveSafePath(
                serverDir,
                "libraries/net/minecraft/server/$mcVersion/server-$mcVersion.jar",
            )
        }
        val replaced = template
            .replace("{LIBRARY_DIR}", "libraries")
            .replace("{ROOT}/", "")
            .replace("{ROOT}", "")
            .replace("{MINECRAFT_VERSION}", mcVersion)
            .replace('\\', '/')
            .trimStart('/')
        return mrpackParser.resolveSafePath(serverDir, replaced)
    }

    /**
     * Converts a Forge/Gradle Maven coordinate (optionally wrapped in `[...]`) into a relative Maven path.
     * Examples:
     * - `[net.minecraft:server:1.19.2-20220805.130853:mappings@txt]`
     *   -> `net/minecraft/server/1.19.2-20220805.130853/server-1.19.2-20220805.130853-mappings.txt`
     * - `org.ow2.asm:asm:9.5` -> `org/ow2/asm/asm/9.5/asm-9.5.jar`
     */
    internal fun parseMavenCoordinateToPath(rawCoord: String): String? {
        val cleaned = rawCoord.trim().removePrefix("[").removeSuffix("]").trim()
        if (cleaned.isEmpty()) return null
        val atIdx = cleaned.indexOf('@')
        val ext = if (atIdx >= 0) cleaned.substring(atIdx + 1).ifBlank { "jar" } else "jar"
        val coordsPart = if (atIdx >= 0) cleaned.substring(0, atIdx) else cleaned
        val parts = coordsPart.split(':')
        if (parts.size < 3) return null
        val group = parts[0].trim()
        val artifact = parts[1].trim()
        val version = parts[2].trim()
        val classifier = parts.getOrNull(3)?.trim().orEmpty()
        if (group.isEmpty() || artifact.isEmpty() || version.isEmpty()) return null

        val groupPath = group.replace('.', '/')
        val fileName = if (classifier.isNotEmpty()) {
            "$artifact-$version-$classifier.$ext"
        } else {
            "$artifact-$version.$ext"
        }
        return "$groupPath/$artifact/$version/$fileName"
    }

    private fun isJarSignatureFile(entryName: String): Boolean {
        val upper = entryName.uppercase()
        return upper.startsWith("META-INF/") && (
            upper.endsWith(".SF") ||
                upper.endsWith(".RSA") ||
                upper.endsWith(".DSA") ||
                upper.endsWith(".EC")
            )
    }

    companion object {
        private const val INSTALL_PROFILE_ENTRY = "install_profile.json"
        private const val VERSION_JSON_ENTRY = "version.json"
        private const val LIB_DOWNLOAD_CONCURRENCY = 6
    }
}
