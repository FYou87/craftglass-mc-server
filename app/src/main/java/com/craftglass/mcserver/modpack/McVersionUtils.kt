package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ServerLoader

/**
 * Pure utilities for parsing Minecraft version numbers (both classic `1.x.y` and year-based `26.x.y`),
 * mapping required Java versions, sorting versions semantically, and detecting loaders from filenames.
 */
object McVersionUtils {

    private val SNAPSHOT_REGEX = Regex("^(\\d{2})w\\d{2}[a-z]$", RegexOption.IGNORE_CASE)
    private val CLASSIC_OR_MODERN_VERSION_REGEX =
        Regex("(?<![0-9.])((?:1\\.\\d{1,2}|2\\d\\.\\d{1,2})(?:\\.\\d{1,2})?)(?![0-9.])")

    /**
     * Detects the required Java major version for a given Minecraft version.
     * - Classic MC `<= 1.20.4` -> Java 17
     * - Classic MC `>= 1.20.5` (including `1.21.x`) -> Java 21
     * - Year-based MC `26.x`+ -> Java 21
     * - Snapshots `24w14a`+ -> Java 21, older snapshots -> Java 17
     */
    fun detectRequiredJavaVersion(mcVersion: String): Int {
        val cleaned = mcVersion.trim()
        if (cleaned.isEmpty()) return JreVersion.JAVA_21.major

        val snapshotMatch = SNAPSHOT_REGEX.matchEntire(cleaned)
        if (snapshotMatch != null) {
            val year = snapshotMatch.groupValues[1].toIntOrNull() ?: 24
            return if (year >= 24) JreVersion.JAVA_21.major else JreVersion.JAVA_17.major
        }

        val core = cleaned.substringBefore('-').substringBefore('_').trim()
        val parts = core.split(".")
        val major = parts.getOrNull(0)?.takeWhile { it.isDigit() }?.toIntOrNull()
            ?: return JreVersion.JAVA_21.major
        if (major >= 2) {
            return JreVersion.JAVA_21.major
        }
        val minor = parts.getOrNull(1)?.takeWhile { it.isDigit() }?.toIntOrNull()
            ?: return JreVersion.JAVA_21.major
        val patch = parts.getOrNull(2)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0

        return if (minor > 20 || (minor == 20 && patch >= 5)) {
            JreVersion.JAVA_21.major
        } else {
            JreVersion.JAVA_17.major
        }
    }

    fun requiredJreVersion(mcVersion: String): JreVersion =
        JreVersion.fromMajor(detectRequiredJavaVersion(mcVersion))

    /**
     * Returns true for clean release Minecraft versions (excludes snapshots, pre-releases, RCs, betas).
     */
    fun isStableReleaseVersion(version: String): Boolean {
        val v = version.trim().lowercase()
        if (v.isEmpty()) return false
        if (SNAPSHOT_REGEX.matches(v)) return false
        if (v.contains('-') || v.contains("pre") || v.contains("rc") ||
            v.contains("alpha") || v.contains("beta") || v.contains("snapshot") ||
            v.contains("combat") || v.contains("april") || v.contains("inf")
        ) {
            return false
        }
        val parts = v.split(".")
        return parts.size in 2..3 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }
    }

    /**
     * Comparator ordering newer Minecraft versions first (e.g. `26.4.1 > 26.1.2 > 1.21.11 > 1.21.4 > 1.20.1`).
     */
    val VERSION_DESC_COMPARATOR: Comparator<String> = Comparator { a, b ->
        val pa = parseNumericVersionParts(a)
        val pb = parseNumericVersionParts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return@Comparator vb.compareTo(va)
        }
        // Prefer clean releases over suffixed builds for identical numeric prefix
        val aClean = !a.contains('-')
        val bClean = !b.contains('-')
        if (aClean != bClean) return@Comparator if (aClean) -1 else 1
        b.compareTo(a)
    }

    fun parseNumericVersionParts(version: String): List<Int> {
        val core = version.trim().substringBefore('-')
        return core.split(".").map { segment ->
            segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    /**
     * Maps a NeoForge Maven release version to its target Minecraft version.
     * Examples:
     * - `21.4.123` -> `1.21.4`
     * - `21.0.167` -> `1.21`
     * - `20.4.237` -> `1.20.4`
     * - `26.4.1.7-beta` -> `26.4.1`
     * - `26.4.0.34-beta` -> `26.4`
     */
    fun mcVersionFromNeoForgeVersion(neoForgeVersion: String): String? {
        val trimmed = neoForgeVersion.trim()
        if (trimmed.startsWith("0.")) return null
        val numeric = trimmed.substringBefore('-')
        val parts = numeric.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size < 3) return null
        val first = parts[0]
        val second = parts[1]
        return when {
            first in 20..25 -> {
                if (second == 0) "1.$first" else "1.$first.$second"
            }
            first >= 26 -> {
                val third = parts[2]
                if (third == 0) "$first.$second" else "$first.$second.$third"
            }
            else -> null
        }
    }

    /**
     * Best-effort extraction of Minecraft version from a jar or pack filename.
     */
    fun extractMcVersionFromFileName(fileName: String, fallback: String): String {
        val match = CLASSIC_OR_MODERN_VERSION_REGEX.find(fileName)
        return match?.groupValues?.getOrNull(1) ?: fallback
    }

    /**
     * Best-effort inference of [ServerLoader] from a jar filename.
     */
    fun inferLoaderFromFileName(fileName: String): ServerLoader {
        val lower = fileName.lowercase()
        return when {
            lower.contains("neoforge") -> ServerLoader.NEOFORGE
            lower.contains("forge") -> ServerLoader.FORGE
            lower.contains("fabric") -> ServerLoader.FABRIC
            lower.contains("quilt") -> ServerLoader.QUILT
            lower.contains("purpur") -> ServerLoader.PURPUR
            lower.contains("paper") -> ServerLoader.PAPER
            lower.contains("vanilla") || lower == "server.jar" || lower.startsWith("minecraft_server") ->
                ServerLoader.VANILLA
            else -> ServerLoader.CUSTOM
        }
    }
}
