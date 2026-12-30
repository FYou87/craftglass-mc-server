package com.craftglass.mcserver.model

enum class ModpackSource {
    MODRINTH,
    LOCAL,
}

data class ModpackSummary(
    val id: String,
    val slug: String = "",
    val title: String,
    val description: String = "",
    val author: String = "",
    val iconUrl: String? = null,
    val downloads: Long = 0L,
    val follows: Long = 0L,
    val categories: List<String> = emptyList(),
    val gameVersions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(),
    val serverSide: String = "required",
    val updatedAt: String = "",
    val source: ModpackSource = ModpackSource.MODRINTH,
)

data class ModpackVersion(
    val id: String,
    val projectId: String,
    val name: String,
    val versionNumber: String,
    val changelog: String = "",
    val gameVersions: List<String> = emptyList(),
    val loaders: List<String> = emptyList(),
    val downloadUrl: String,
    val fileName: String,
    val fileSizeBytes: Long = 0L,
    val sha1: String? = null,
    val sha512: String? = null,
    val datePublished: String = "",
    val isFeatured: Boolean = false,
)

enum class ModpackSortBy(val apiValue: String) {
    RELEVANCE("relevance"),
    DOWNLOADS("downloads"),
    UPDATED("updated"),
    FOLLOWS("follows"),
}

data class ModpackSearchQuery(
    val query: String = "",
    val mcVersion: String? = null,
    val loader: ServerLoader? = null,
    val category: String? = null,
    val sortBy: ModpackSortBy = ModpackSortBy.DOWNLOADS,
    val offset: Int = 0,
    val limit: Int = 20,
)

data class ModpackSearchResult(
    val hits: List<ModpackSummary> = emptyList(),
    val offset: Int = 0,
    val limit: Int = 20,
    val totalHits: Int = 0,
)

data class ServerCoreOption(
    val loader: ServerLoader,
    val mcVersion: String,
    val buildId: String,
    val displayName: String,
    val downloadUrl: String,
    val fileName: String,
    val requiredJavaVersion: Int,
    val isInstaller: Boolean = false,
)

enum class InstallStage {
    IDLE,
    PREPARING,
    DOWNLOADING_PACK,
    RESOLVING_LOADER,
    INSTALLING_LOADER,
    DOWNLOADING_MODS,
    EXTRACTING_OVERRIDES,
    CONFIGURING,
    COMPLETED,
    FAILED,
}

data class InstallProgress(
    val stage: InstallStage = InstallStage.IDLE,
    val message: String = "",
    val currentItem: String? = null,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val overallProgress: Float = 0f,
    val error: String? = null,
)
