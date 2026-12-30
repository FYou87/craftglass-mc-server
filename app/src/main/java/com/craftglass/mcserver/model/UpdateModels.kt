package com.craftglass.mcserver.model

data class AppUpdateInfo(
    val tagName: String,
    val versionName: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long = 0L,
    val apkSha256: String? = null,
    val isPrerelease: Boolean = false,
)

sealed class UpdateCheckState {
    object Idle : UpdateCheckState()
    object Checking : UpdateCheckState()
    data class UpToDate(
        val currentVersion: String,
        val latestTag: String?,
        val checkedAtMs: Long,
    ) : UpdateCheckState()

    data class UpdateAvailable(
        val info: AppUpdateInfo,
    ) : UpdateCheckState()

    data class Error(
        val message: String,
    ) : UpdateCheckState()
}

sealed class UpdateDownloadState {
    object Idle : UpdateDownloadState()
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val progress: Float,
        val message: String,
    ) : UpdateDownloadState()

    data class Verifying(
        val message: String,
    ) : UpdateDownloadState()

    data class ReadyToInstall(
        val apkPath: String,
        val info: AppUpdateInfo,
    ) : UpdateDownloadState()

    data class Failed(
        val message: String,
    ) : UpdateDownloadState()
}
