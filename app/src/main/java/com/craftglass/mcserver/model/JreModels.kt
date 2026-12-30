package com.craftglass.mcserver.model

enum class JreVersion(
    val major: Int,
    val displayName: String,
) {
    JAVA_17(17, "Java 17 (LTS)"),
    JAVA_21(21, "Java 21 (LTS)");

    companion object {
        fun fromMajor(major: Int): JreVersion =
            if (major <= 17) JAVA_17 else JAVA_21

        fun recommendedForMcVersion(mcVersion: String): JreVersion {
            val cleaned = mcVersion.trim()
            if (cleaned.isEmpty()) return JAVA_21

            // Handle weekly snapshots such as "24w14a" / "25w02a"
            val snapshotMatch = Regex("""^(\d{2})w(\d{2})[a-z]$""", RegexOption.IGNORE_CASE)
                .matchEntire(cleaned)
            if (snapshotMatch != null) {
                val year = snapshotMatch.groupValues[1].toIntOrNull() ?: return JAVA_21
                val week = snapshotMatch.groupValues[2].toIntOrNull() ?: return JAVA_21
                return if (year > 24 || (year == 24 && week >= 14)) JAVA_21 else JAVA_17
            }

            val parts = cleaned.split(".")
            val major = parts.getOrNull(0)?.takeWhile { it.isDigit() }?.toIntOrNull()
                ?: return JAVA_21
            // Post-1.x release numbering (e.g. 26.x) always requires Java 21+
            if (major >= 2) return JAVA_21

            val minor = parts.getOrNull(1)?.takeWhile { it.isDigit() }?.toIntOrNull()
                ?: return JAVA_21
            val patch = parts.getOrNull(2)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            return if (minor > 20 || (minor == 20 && patch >= 5)) JAVA_21 else JAVA_17
        }
    }
}

data class JreRuntimeInfo(
    val version: JreVersion,
    val installed: Boolean = false,
    val binaryPath: String? = null,
    val versionOutput: String? = null,
    val diskSizeBytes: Long = 0L,
    val abi: String = "",
)

enum class JreDownloadStage {
    IDLE,
    RESOLVING,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,
    FAILED,
}

data class JreDownloadProgress(
    val version: JreVersion,
    val stage: JreDownloadStage = JreDownloadStage.IDLE,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val progress: Float = 0f,
    val message: String = "",
    val error: String? = null,
)
