package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ModpackSearchQuery
import com.craftglass.mcserver.model.ModpackSearchResult
import com.craftglass.mcserver.model.ModpackSortBy
import com.craftglass.mcserver.model.ModpackSource
import com.craftglass.mcserver.model.ModpackSummary
import com.craftglass.mcserver.model.ModpackVersion
import com.craftglass.mcserver.model.ServerLoader
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Curated Chinese category presets for quick server-compatible modpack discovery.
 */
enum class CuratedModpackPreset(
    val id: String,
    val displayName: String,
    val category: String?,
    val sortBy: ModpackSortBy = ModpackSortBy.DOWNLOADS,
) {
    POPULAR("popular", "热门整合包", category = null, sortBy = ModpackSortBy.DOWNLOADS),
    OPTIMIZATION("optimization", "性能优化", category = "optimization", sortBy = ModpackSortBy.DOWNLOADS),
    ADVENTURE("adventure", "冒险RPG", category = "adventure", sortBy = ModpackSortBy.DOWNLOADS),
    TECHNOLOGY("technology", "科技工业", category = "technology", sortBy = ModpackSortBy.DOWNLOADS),
    LIGHTWEIGHT("lightweight", "轻量化联机", category = "lightweight", sortBy = ModpackSortBy.DOWNLOADS),
    MULTIPLAYER("multiplayer", "多人联机", category = "multiplayer", sortBy = ModpackSortBy.DOWNLOADS),
    MAGIC("magic", "魔法奇幻", category = "magic", sortBy = ModpackSortBy.DOWNLOADS),
}

/**
 * Live Modrinth API v2 client with MCIM China mirror + automatic official upstream fallback.
 * Always filters modpack searches to server-compatible packs (`server_side:required` OR `server_side:optional`).
 */
class ModrinthClient(
    private val httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
    private val endpoints: MirrorEndpointResolver = MirrorEndpointResolver(),
) {

    suspend fun searchModpacks(
        query: ModpackSearchQuery,
        useMirror: Boolean = true,
    ): Result<ModpackSearchResult> = runCatching {
        val facets = buildSearchFacets(query)
        val params = LinkedHashMap<String, String>()
        if (query.query.isNotBlank()) {
            params["query"] = query.query.trim()
        }
        params["facets"] = facets
        params["index"] = query.sortBy.apiValue
        params["offset"] = query.offset.coerceAtLeast(0).toString()
        params["limit"] = query.limit.coerceIn(1, 100).toString()

        val pathAndQuery = "search?${encodeQueryParams(params)}"
        val urls = endpoints.modrinthApiUrls(pathAndQuery, useMirror)
        val body = HttpHelper.getStringWithFallback(httpClient, urls)
        parseSearchResponse(body)
    }

    suspend fun getModpackVersions(
        projectId: String,
        mcVersion: String? = null,
        loader: String? = null,
        useMirror: Boolean = true,
    ): Result<List<ModpackVersion>> = runCatching {
        val trimmedId = projectId.trim()
        require(trimmedId.isNotEmpty()) { "projectId must not be blank" }

        val params = LinkedHashMap<String, String>()
        if (!mcVersion.isNullOrBlank()) {
            params["game_versions"] = """["${escapeJson(mcVersion.trim())}"]"""
        }
        if (!loader.isNullOrBlank()) {
            params["loaders"] = """["${escapeJson(loader.trim().lowercase())}"]"""
        }

        val pathAndQuery = if (params.isEmpty()) {
            "project/${encodePathSegment(trimmedId)}/version"
        } else {
            "project/${encodePathSegment(trimmedId)}/version?${encodeQueryParams(params)}"
        }
        val urls = endpoints.modrinthApiUrls(pathAndQuery, useMirror)
        val body = HttpHelper.getStringWithFallback(httpClient, urls)

        val parsed = parseVersionsResponse(body, trimmedId)
        parsed.filter { version ->
            val mcOk = mcVersion.isNullOrBlank() ||
                version.gameVersions.any { it.equals(mcVersion.trim(), ignoreCase = true) }
            val loaderOk = loader.isNullOrBlank() ||
                version.loaders.any { it.equals(loader.trim(), ignoreCase = true) }
            mcOk && loaderOk
        }.sortedByDescending { it.datePublished }
    }

    suspend fun getCuratedRecommendedModpacks(
        preset: CuratedModpackPreset = CuratedModpackPreset.POPULAR,
        mcVersion: String? = null,
        loader: ServerLoader? = null,
        limit: Int = 20,
        offset: Int = 0,
        useMirror: Boolean = true,
    ): Result<ModpackSearchResult> {
        val searchQuery = ModpackSearchQuery(
            query = "",
            mcVersion = mcVersion?.takeIf { it.isNotBlank() },
            loader = loader,
            category = preset.category,
            sortBy = preset.sortBy,
            offset = offset,
            limit = limit,
        )
        return searchModpacks(searchQuery, useMirror)
    }

    suspend fun getProjectDetails(
        projectId: String,
        useMirror: Boolean = true,
    ): Result<ModpackSummary> = runCatching {
        val trimmedId = projectId.trim()
        require(trimmedId.isNotEmpty()) { "projectId must not be blank" }
        val urls = endpoints.modrinthApiUrls("project/${encodePathSegment(trimmedId)}", useMirror)
        val body = HttpHelper.getStringWithFallback(httpClient, urls)
        val obj = JsonParser.parseString(body).asJsonObject
        parseProjectObject(obj)
    }

    internal fun buildSearchFacets(query: ModpackSearchQuery): String {
        val outer = JsonArray()
        outer.add(JsonArray().apply { add("project_type:modpack") })
        outer.add(JsonArray().apply {
            add("server_side:required")
            add("server_side:optional")
        })

        val mc = query.mcVersion?.trim().orEmpty()
        if (mc.isNotEmpty()) {
            outer.add(JsonArray().apply { add("versions:$mc") })
        }

        val loader = query.loader
        if (loader != null && loader in SUPPORTED_MODPACK_LOADERS) {
            outer.add(JsonArray().apply { add("categories:${loader.id}") })
        }

        val category = query.category?.trim()?.lowercase().orEmpty()
        if (category.isNotEmpty()) {
            outer.add(JsonArray().apply { add("categories:$category") })
        }

        return outer.toString()
    }

    internal fun parseSearchResponse(json: String): ModpackSearchResult {
        val root = JsonParser.parseString(json).asJsonObject
        val hitsArray = root.getAsJsonArray("hits") ?: JsonArray()
        val hits = ArrayList<ModpackSummary>(hitsArray.size())
        for (element in hitsArray) {
            if (!element.isJsonObject) continue
            val hit = element.asJsonObject
            hits.add(parseSearchHit(hit))
        }
        return ModpackSearchResult(
            hits = hits,
            offset = root.optInt("offset", 0),
            limit = root.optInt("limit", hits.size),
            totalHits = root.optInt("total_hits", hits.size),
        )
    }

    private fun parseSearchHit(obj: JsonObject): ModpackSummary {
        val allCategories = obj.optStringList("categories")
        val displayCategories = obj.optStringList("display_categories")
        val loaders = allCategories.filter { it.lowercase() in KNOWN_LOADER_IDS }.distinct()
        val nonLoaderCategories = if (displayCategories.isNotEmpty()) {
            displayCategories.filterNot { it.lowercase() in KNOWN_LOADER_IDS }
        } else {
            allCategories.filterNot { it.lowercase() in KNOWN_LOADER_IDS }
        }

        return ModpackSummary(
            id = obj.optString("project_id").ifEmpty { obj.optString("id") },
            slug = obj.optString("slug"),
            title = obj.optString("title").ifEmpty { obj.optString("slug") },
            description = obj.optString("description"),
            author = obj.optString("author"),
            iconUrl = obj.optNullableString("icon_url"),
            downloads = obj.optLong("downloads", 0L),
            follows = obj.optLong("follows", 0L),
            categories = nonLoaderCategories,
            gameVersions = obj.optStringList("versions"),
            loaders = loaders,
            serverSide = obj.optString("server_side").ifEmpty { "required" },
            updatedAt = obj.optString("date_modified"),
            source = ModpackSource.MODRINTH,
        )
    }

    private fun parseProjectObject(obj: JsonObject): ModpackSummary {
        val categories = obj.optStringList("categories")
        val loaders = obj.optStringList("loaders").ifEmpty {
            categories.filter { it.lowercase() in KNOWN_LOADER_IDS }
        }
        return ModpackSummary(
            id = obj.optString("id"),
            slug = obj.optString("slug"),
            title = obj.optString("title").ifEmpty { obj.optString("slug") },
            description = obj.optString("description"),
            author = obj.optString("author"),
            iconUrl = obj.optNullableString("icon_url"),
            downloads = obj.optLong("downloads", 0L),
            follows = obj.optLong("followers", obj.optLong("follows", 0L)),
            categories = categories.filterNot { it.lowercase() in KNOWN_LOADER_IDS },
            gameVersions = obj.optStringList("game_versions"),
            loaders = loaders.distinct(),
            serverSide = obj.optString("server_side").ifEmpty { "required" },
            updatedAt = obj.optString("updated"),
            source = ModpackSource.MODRINTH,
        )
    }

    internal fun parseVersionsResponse(json: String, fallbackProjectId: String): List<ModpackVersion> {
        val array = JsonParser.parseString(json).asJsonArray
        val versions = ArrayList<ModpackVersion>(array.size())

        for (element in array) {
            if (!element.isJsonObject) continue
            val obj = element.asJsonObject
            val files = obj.getAsJsonArray("files") ?: continue
            val selectedFile = selectBestMrpackFile(files) ?: continue
            val hashes = selectedFile.getAsJsonObject("hashes")

            val downloadUrl = selectedFile.optString("url")
            val fileName = selectedFile.optString("filename")
            if (downloadUrl.isEmpty() || fileName.isEmpty()) continue

            versions.add(
                ModpackVersion(
                    id = obj.optString("id"),
                    projectId = obj.optString("project_id").ifEmpty { fallbackProjectId },
                    name = obj.optString("name").ifEmpty { obj.optString("version_number") },
                    versionNumber = obj.optString("version_number"),
                    changelog = obj.optString("changelog"),
                    gameVersions = obj.optStringList("game_versions"),
                    loaders = obj.optStringList("loaders"),
                    downloadUrl = downloadUrl,
                    fileName = fileName,
                    fileSizeBytes = selectedFile.optLong("size", 0L),
                    sha1 = hashes?.optNullableString("sha1"),
                    sha512 = hashes?.optNullableString("sha512"),
                    datePublished = obj.optString("date_published"),
                    isFeatured = obj.optBoolean("featured", false),
                ),
            )
        }
        return versions
    }

    private fun selectBestMrpackFile(files: JsonArray): JsonObject? {
        val objects = files.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
        if (objects.isEmpty()) return null
        val mrpacks = objects.filter { it.optString("filename").endsWith(".mrpack", ignoreCase = true) }
        if (mrpacks.isNotEmpty()) {
            // Prefer dedicated server-side `.mrpack` when authors publish one alongside the client pack
            // (e.g., `Zombie Invade 100 Days 2.3 [server].mrpack`: 10.8 MB / 83 server mods vs 29.9 MB / 129 client+server mods).
            mrpacks.firstOrNull { isServerPackFileName(it.optString("filename")) }?.let { return it }
            return mrpacks.firstOrNull { it.optBoolean("primary", false) } ?: mrpacks.first()
        }
        return objects.firstOrNull { it.optBoolean("primary", false) } ?: objects.first()
    }

    private fun isServerPackFileName(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return lower.contains("[server]") ||
            lower.contains("(server)") ||
            lower.contains("-server.") ||
            lower.contains("_server.") ||
            lower.contains(" server.") ||
            lower.contains("serverpack") ||
            lower.contains("server-pack") ||
            lower.contains("server_pack")
    }

    private fun encodeQueryParams(params: Map<String, String>): String =
        params.entries.joinToString("&") { (k, v) ->
            "${encodeUrlComponent(k)}=${encodeUrlComponent(v)}"
        }

    private fun encodeUrlComponent(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun encodePathSegment(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun escapeJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        private val KNOWN_LOADER_IDS = setOf("fabric", "forge", "neoforge", "quilt")
        private val SUPPORTED_MODPACK_LOADERS = setOf(
            ServerLoader.FABRIC,
            ServerLoader.FORGE,
            ServerLoader.NEOFORGE,
            ServerLoader.QUILT,
        )
    }
}

internal fun JsonObject.optString(key: String, default: String = ""): String {
    val el: JsonElement = get(key) ?: return default
    return if (el.isJsonNull) default else runCatching { el.asString }.getOrDefault(default)
}

internal fun JsonObject.optNullableString(key: String): String? {
    val el: JsonElement = get(key) ?: return null
    if (el.isJsonNull) return null
    return runCatching { el.asString }.getOrNull()?.takeIf { it.isNotBlank() }
}

internal fun JsonObject.optInt(key: String, default: Int = 0): Int {
    val el: JsonElement = get(key) ?: return default
    return if (el.isJsonNull) default else runCatching { el.asInt }.getOrDefault(default)
}

internal fun JsonObject.optLong(key: String, default: Long = 0L): Long {
    val el: JsonElement = get(key) ?: return default
    return if (el.isJsonNull) default else runCatching { el.asLong }.getOrDefault(default)
}

internal fun JsonObject.optBoolean(key: String, default: Boolean = false): Boolean {
    val el: JsonElement = get(key) ?: return default
    return if (el.isJsonNull) default else runCatching { el.asBoolean }.getOrDefault(default)
}

internal fun JsonObject.optStringList(key: String): List<String> {
    val arr = get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        if (el.isJsonNull) null else runCatching { el.asString }.getOrNull()
    }
}
