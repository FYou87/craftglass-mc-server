package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ServerLoader
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

data class MrpackEnv(
    val client: String? = null,
    val server: String? = null,
) {
    /**
     * Per Modrinth `.mrpack` spec, a file is server-compatible unless `env.server == "unsupported"`.
     */
    fun isServerCompatible(): Boolean = !server.equals("unsupported", ignoreCase = true)
}

data class MrpackFileEntry(
    val path: String,
    val sha1: String? = null,
    val sha512: String? = null,
    val env: MrpackEnv? = null,
    val downloads: List<String> = emptyList(),
    val fileSize: Long = 0L,
) {
    /**
     * Dedicated Minecraft servers never need client-only `resourcepacks/` or `shaderpacks/`
     * archives, nor entries explicitly marked `env.server == "unsupported"`.
     */
    fun isServerIncluded(): Boolean {
        if (env?.isServerCompatible() == false) return false
        val normalized = path.replace('\\', '/').trimStart('/').lowercase()
        if (normalized.startsWith("resourcepacks/") || normalized.startsWith("shaderpacks/")) {
            return false
        }
        return true
    }

    fun isServerOptional(): Boolean =
        env?.server.equals("optional", ignoreCase = true)
}

data class MrpackDependencies(
    val minecraft: String,
    val loader: ServerLoader,
    val loaderVersion: String,
    val rawDependencies: Map<String, String>,
)

data class MrpackManifest(
    val formatVersion: Int,
    val game: String,
    val versionId: String,
    val name: String,
    val summary: String? = null,
    val dependencies: MrpackDependencies,
    val allFiles: List<MrpackFileEntry>,
    val serverFiles: List<MrpackFileEntry>,
    val skippedClientOnlyCount: Int,
    val requiredJavaVersion: Int,
)

/**
 * Pure, unit-testable parser for Modrinth `.mrpack` archives and `modrinth.index.json` manifests.
 *
 * Responsibilities:
 * - Extracts pack metadata and dependencies (`minecraft`, `fabric-loader`, `forge`, `neoforge`, `quilt-loader`)
 * - Automatically filters OUT client-only mods (`env.server == "unsupported"`)
 * - Detects required Java version (Java 17 vs Java 21)
 * - Enforces strict path traversal (zip-slip) protection on all manifest & archive paths
 */
class MrpackParser {

    fun parseIndexJson(json: String): MrpackManifest {
        val root = JsonParser.parseString(json).asJsonObject
        val formatVersion = root.optInt("formatVersion", 1)
        val game = root.optString("game", "minecraft")
        val versionId = root.optString("versionId")
        val name = root.optString("name").ifEmpty { "Imported Modpack" }
        val summary = root.optNullableString("summary")

        val depsObj = root.getAsJsonObject("dependencies")
            ?: throw IllegalArgumentException("modrinth.index.json missing 'dependencies'")
        val rawDeps = LinkedHashMap<String, String>()
        for ((k, v) in depsObj.entrySet()) {
            if (!v.isJsonNull) {
                rawDeps[k] = v.asString.trim()
            }
        }

        val mcVersion = rawDeps["minecraft"]?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("modrinth.index.json missing 'dependencies.minecraft'")

        val (loader, loaderVersion) = resolveLoaderDependency(rawDeps)

        val filesArr = root.getAsJsonArray("files")
        val allFiles = ArrayList<MrpackFileEntry>(filesArr?.size() ?: 0)
        if (filesArr != null) {
            for (el in filesArr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val rawPath = obj.optString("path")
                validateRelativePath(rawPath)

                val hashesObj = obj.getAsJsonObject("hashes")
                val envObj = obj.getAsJsonObject("env")
                val env = if (envObj != null) {
                    MrpackEnv(
                        client = envObj.optNullableString("client"),
                        server = envObj.optNullableString("server"),
                    )
                } else {
                    null
                }
                val downloads = obj.optStringList("downloads")
                val fileSize = obj.optLong("fileSize", 0L)

                allFiles.add(
                    MrpackFileEntry(
                        path = normalizeRelativePath(rawPath),
                        sha1 = hashesObj?.optNullableString("sha1"),
                        sha512 = hashesObj?.optNullableString("sha512"),
                        env = env,
                        downloads = downloads,
                        fileSize = fileSize,
                    ),
                )
            }
        }

        val serverFiles = allFiles.filter { it.isServerIncluded() }
        val skippedClientOnly = allFiles.size - serverFiles.size
        val requiredJava = McVersionUtils.detectRequiredJavaVersion(mcVersion)

        return MrpackManifest(
            formatVersion = formatVersion,
            game = game,
            versionId = versionId,
            name = name,
            summary = summary,
            dependencies = MrpackDependencies(
                minecraft = mcVersion,
                loader = loader,
                loaderVersion = loaderVersion,
                rawDependencies = rawDeps,
            ),
            allFiles = allFiles,
            serverFiles = serverFiles,
            skippedClientOnlyCount = skippedClientOnly,
            requiredJavaVersion = requiredJava,
        )
    }

    fun parseFromArchive(mrpackFile: File): MrpackManifest {
        if (!mrpackFile.isFile) {
            throw IOException("Modpack archive not found: ${mrpackFile.absolutePath}")
        }
        ZipFile(mrpackFile).use { zip ->
            val indexEntry = zip.getEntry(INDEX_FILE_NAME)
                ?: zip.entries().asSequence().firstOrNull { entry ->
                    !entry.isDirectory && entry.name.replace('\\', '/').endsWith("/$INDEX_FILE_NAME")
                }
                ?: throw IOException("Archive does not contain $INDEX_FILE_NAME")

            val json = zip.getInputStream(indexEntry).bufferedReader(StandardCharsets.UTF_8).use {
                it.readText()
            }
            return parseIndexJson(json)
        }
    }

    /**
     * Resolves [relativePath] strictly inside [baseDir], throwing [SecurityException] on any
     * zip-slip / path traversal / absolute path escape attempt.
     */
    fun resolveSafePath(baseDir: File, relativePath: String): File {
        validateRelativePath(relativePath)
        val normalized = normalizeRelativePath(relativePath)
        val canonicalBase = baseDir.canonicalFile
        val target = File(canonicalBase, normalized).canonicalFile
        val basePath = canonicalBase.path
        val targetPath = target.path
        val prefix = if (basePath.endsWith(File.separator)) basePath else "$basePath${File.separator}"
        if (targetPath != basePath && !targetPath.startsWith(prefix)) {
            throw SecurityException("Blocked path traversal outside target directory: $relativePath")
        }
        return target
    }

    fun validateRelativePath(rawPath: String) {
        if (rawPath.isBlank()) {
            throw SecurityException("Empty file path is not allowed")
        }
        if (rawPath.contains('\u0000')) {
            throw SecurityException("Null byte in path is not allowed: $rawPath")
        }
        val normalized = rawPath.replace('\\', '/')
        if (normalized.startsWith("/") || WINDOWS_DRIVE_REGEX.containsMatchIn(normalized)) {
            throw SecurityException("Absolute path is not allowed: $rawPath")
        }
        val segments = normalized.split("/")
        if (segments.any { it == ".." }) {
            throw SecurityException("Path traversal ('..') is not allowed: $rawPath")
        }
    }

    private fun normalizeRelativePath(rawPath: String): String =
        rawPath.replace('\\', '/').trimStart('/')

    private fun resolveLoaderDependency(deps: Map<String, String>): Pair<ServerLoader, String> {
        return when {
            !deps["neoforge"].isNullOrBlank() -> ServerLoader.NEOFORGE to deps["neoforge"]!!
            !deps["forge"].isNullOrBlank() -> ServerLoader.FORGE to deps["forge"]!!
            !deps["fabric-loader"].isNullOrBlank() -> ServerLoader.FABRIC to deps["fabric-loader"]!!
            !deps["quilt-loader"].isNullOrBlank() -> ServerLoader.QUILT to deps["quilt-loader"]!!
            else -> ServerLoader.VANILLA to ""
        }
    }

    companion object {
        const val INDEX_FILE_NAME = "modrinth.index.json"
        private val WINDOWS_DRIVE_REGEX = Regex("^[A-Za-z]:")
    }
}
