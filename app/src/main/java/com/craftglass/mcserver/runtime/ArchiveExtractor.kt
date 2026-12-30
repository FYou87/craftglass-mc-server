package com.craftglass.mcserver.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Safe multi-format archive extractor (.tar.xz, .tar.gz, .tgz, .tar, .zip) and ZIP archiver.
 * Protects against zip-slip path traversal, preserves POSIX symlinks and executable permissions.
 */
object ArchiveExtractor {

    enum class ArchiveFormat {
        TAR_XZ,
        TAR_GZ,
        TAR,
        ZIP,
    }

    data class PendingSymlink(
        val linkFile: File,
        val targetRaw: String,
    )

    /**
     * Detects archive format from magic header bytes first, falling back to [fileNameHint].
     */
    fun detectFormat(file: File, fileNameHint: String = file.name): ArchiveFormat {
        val header = ByteArray(6)
        val read = FileInputStream(file).use { it.read(header) }
        if (read >= 6 &&
            header[0] == 0xFD.toByte() &&
            header[1] == 0x37.toByte() &&
            header[2] == 0x7A.toByte() &&
            header[3] == 0x58.toByte() &&
            header[4] == 0x5A.toByte() &&
            header[5] == 0x00.toByte()
        ) {
            return ArchiveFormat.TAR_XZ
        }
        if (read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()) {
            return ArchiveFormat.TAR_GZ
        }
        if (read >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte() || header[2] == 0x07.toByte())
        ) {
            return ArchiveFormat.ZIP
        }

        val lower = fileNameHint.trim().lowercase()
        return when {
            lower.endsWith(".tar.xz") || lower.endsWith(".txz") || lower.endsWith(".xz") -> ArchiveFormat.TAR_XZ
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".gz") -> ArchiveFormat.TAR_GZ
            lower.endsWith(".zip") -> ArchiveFormat.ZIP
            lower.endsWith(".tar") -> ArchiveFormat.TAR
            else -> throw IOException("不支持的压缩包格式: $fileNameHint (仅支持 .tar.xz / .tar.gz / .zip)")
        }
    }

    /**
     * Extracts [archiveFile] into [destinationDir], preserving symlinks and executable permissions.
     * Returns the number of entries extracted.
     */
    fun extract(
        archiveFile: File,
        destinationDir: File,
        fileNameHint: String = archiveFile.name,
        onEntryExtracted: ((entriesCount: Int, entryName: String) -> Unit)? = null,
    ): Int {
        if (!destinationDir.exists() && !destinationDir.mkdirs()) {
            throw IOException("无法创建解压目录: ${destinationDir.absolutePath}")
        }
        val destCanonical = destinationDir.canonicalFile
        val format = detectFormat(archiveFile, fileNameHint)

        return when (format) {
            ArchiveFormat.TAR_XZ -> FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    XZCompressorInputStream(bis).use { xzis ->
                        extractTarStream(xzis, destCanonical, onEntryExtracted)
                    }
                }
            }

            ArchiveFormat.TAR_GZ -> FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    GzipCompressorInputStream(bis).use { gzis ->
                        extractTarStream(gzis, destCanonical, onEntryExtracted)
                    }
                }
            }

            ArchiveFormat.TAR -> FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    extractTarStream(bis, destCanonical, onEntryExtracted)
                }
            }

            ArchiveFormat.ZIP -> FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 64 * 1024).use { bis ->
                    extractZipStream(bis, destCanonical, onEntryExtracted)
                }
            }
        }
    }

    private fun extractTarStream(
        inputStream: InputStream,
        destCanonical: File,
        onEntryExtracted: ((Int, String) -> Unit)?,
    ): Int {
        var count = 0
        val pendingSymlinks = mutableListOf<PendingSymlink>()
        val buffer = ByteArray(64 * 1024)

        TarArchiveInputStream(inputStream).use { tarIn ->
            while (true) {
                val entry: TarArchiveEntry = tarIn.nextEntry ?: break
                val normalizedName = sanitizeEntryName(entry.name) ?: continue
                val outFile = resolveSafeChild(destCanonical, normalizedName)

                when {
                    entry.isDirectory -> {
                        if (!outFile.exists() && !outFile.mkdirs()) {
                            throw IOException("无法创建目录: ${outFile.absolutePath}")
                        }
                    }

                    entry.isSymbolicLink -> {
                        outFile.parentFile?.mkdirs()
                        pendingSymlinks.add(PendingSymlink(outFile, entry.linkName))
                    }

                    entry.isLink -> {
                        // Hard link inside tar archive
                        val targetName = sanitizeEntryName(entry.linkName)
                        if (targetName != null) {
                            val targetFile = resolveSafeChild(destCanonical, targetName)
                            outFile.parentFile?.mkdirs()
                            if (targetFile.exists()) {
                                if (outFile.exists()) outFile.delete()
                                try {
                                    Files.createLink(outFile.toPath(), targetFile.toPath())
                                } catch (_: Throwable) {
                                    targetFile.copyTo(outFile, overwrite = true)
                                }
                            }
                        }
                    }

                    else -> {
                        outFile.parentFile?.mkdirs()
                        if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                            outFile.delete()
                        }
                        BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { bos ->
                            while (true) {
                                val read = tarIn.read(buffer)
                                if (read <= 0) break
                                bos.write(buffer, 0, read)
                            }
                        }
                        applyUnixMode(outFile, entry.mode)
                    }
                }

                count++
                onEntryExtracted?.invoke(count, normalizedName)
            }
        }

        // Materialize symlinks after all regular files exist
        for (symlink in pendingSymlinks) {
            createSafeSymlink(destCanonical, symlink)
        }

        return count
    }

    private fun extractZipStream(
        inputStream: InputStream,
        destCanonical: File,
        onEntryExtracted: ((Int, String) -> Unit)?,
    ): Int {
        var count = 0
        val buffer = ByteArray(64 * 1024)

        ZipArchiveInputStream(inputStream).use { zipIn ->
            while (true) {
                val entry = zipIn.nextEntry ?: break
                val normalizedName = sanitizeEntryName(entry.name) ?: continue
                val outFile = resolveSafeChild(destCanonical, normalizedName)

                if (entry.isDirectory) {
                    if (!outFile.exists() && !outFile.mkdirs()) {
                        throw IOException("无法创建目录: ${outFile.absolutePath}")
                    }
                } else {
                    outFile.parentFile?.mkdirs()
                    if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) {
                        outFile.delete()
                    }
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { bos ->
                        while (true) {
                            val read = zipIn.read(buffer)
                            if (read <= 0) break
                            bos.write(buffer, 0, read)
                        }
                    }
                    if (entry.unixMode != 0) {
                        applyUnixMode(outFile, entry.unixMode)
                    }
                }
                count++
                onEntryExtracted?.invoke(count, normalizedName)
            }
        }
        return count
    }

    private fun createSafeSymlink(destCanonical: File, symlink: PendingSymlink) {
        val linkFile = symlink.linkFile
        val rawTarget = symlink.targetRaw.trim()
        if (rawTarget.isEmpty()) return

        // Validate that symlink target does not escape the destination root
        val parentCanonical = (linkFile.parentFile ?: destCanonical).canonicalFile
        val resolvedTarget = if (rawTarget.startsWith("/")) {
            // Reject absolute symlinks pointing outside destCanonical
            File(rawTarget).canonicalFile
        } else {
            File(parentCanonical, rawTarget).canonicalFile
        }
        val destPath = destCanonical.toPath()
        if (!resolvedTarget.toPath().startsWith(destPath)) {
            return
        }

        val linkPath: Path = linkFile.toPath()
        try {
            if (Files.exists(linkPath) || Files.isSymbolicLink(linkPath)) {
                Files.delete(linkPath)
            }
            Files.createSymbolicLink(linkPath, Paths.get(rawTarget))
        } catch (_: Throwable) {
            // Fallback for filesystems/OS without symlink privileges (e.g. Windows JVM tests)
            if (resolvedTarget.exists() && resolvedTarget.isFile) {
                resolvedTarget.copyTo(linkFile, overwrite = true)
                if (resolvedTarget.canExecute()) {
                    linkFile.setExecutable(true, false)
                }
            }
        }
    }

    private fun sanitizeEntryName(rawName: String): String? {
        val cleaned = rawName.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "./") return null
        val stripped = if (cleaned.startsWith("./")) cleaned.removePrefix("./") else cleaned
        if (stripped.isEmpty()) return null
        return stripped
    }

    /**
     * Resolves a relative archive entry inside [destCanonical], throwing [SecurityException]
     * if the resulting path attempts zip-slip traversal outside [destCanonical].
     */
    fun resolveSafeChild(destCanonical: File, relativePath: String): File {
        val candidate = File(destCanonical, relativePath).canonicalFile
        val rootPath = destCanonical.canonicalFile.toPath()
        if (!candidate.toPath().startsWith(rootPath)) {
            throw SecurityException("检测到非法压缩包路径穿越: $relativePath")
        }
        return candidate
    }

    private fun applyUnixMode(file: File, mode: Int) {
        if (mode == 0) return
        val isExecutable = (mode and 0b001_001_001) != 0
        if (isExecutable) {
            file.setExecutable(true, false)
        }
        file.setReadable(true, false)
    }

    /**
     * If [rootDir] contains only a single subdirectory (and no files), moves its contents up
     * into [rootDir] so JRE layouts like `jdk-21.0.3/bin/java` normalize to `rootDir/bin/java`.
     */
    fun unwrapSingleTopLevelDirectoryIfNeeded(rootDir: File, markerSubPath: String = "bin/java") {
        if (File(rootDir, markerSubPath).exists()) return
        val children = rootDir.listFiles() ?: return
        val dirs = children.filter { it.isDirectory && !it.name.startsWith(".") }
        val files = children.filter { it.isFile && !it.name.startsWith(".") }
        if (dirs.size == 1 && files.isEmpty()) {
            val inner = dirs.first()
            val innerChildren = inner.listFiles() ?: return
            for (child in innerChildren) {
                val target = File(rootDir, child.name)
                if (!child.renameTo(target)) {
                    child.copyRecursively(target, overwrite = true)
                    child.deleteRecursively()
                }
            }
            inner.deleteRecursively()
        }
    }

    /**
     * Zips one or more files/directories into [outputZip] safely, preserving relative paths.
     */
    fun createZipArchive(
        baseDir: File,
        targets: List<File>,
        outputZip: File,
        excludedFileNames: Set<String> = setOf("session.lock"),
        onFileArchived: ((archivedCount: Int, totalCount: Int) -> Unit)? = null,
    ): File {
        outputZip.parentFile?.mkdirs()
        val baseCanonical = baseDir.canonicalFile
        val filesToPack = mutableListOf<File>()

        for (target in targets) {
            if (!target.exists()) continue
            if (target.isFile) {
                if (target.name !in excludedFileNames) {
                    filesToPack.add(target)
                }
            } else {
                target.walkTopDown().forEach { f ->
                    if (f.isFile && f.name !in excludedFileNames) {
                        filesToPack.add(f)
                    }
                }
            }
        }

        val total = filesToPack.size
        val tempZip = File(outputZip.parentFile, "${outputZip.name}.tmp")
        val buffer = ByteArray(64 * 1024)

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip), 64 * 1024)).use { zos ->
                filesToPack.forEachIndexed { index, file ->
                    val relativePath = file.canonicalFile.relativeTo(baseCanonical).path
                        .replace('\\', '/')
                    val entry = ZipEntry(relativePath)
                    entry.time = file.lastModified()
                    zos.putNextEntry(entry)
                    try {
                        FileInputStream(file).use { fis ->
                            while (true) {
                                val read = fis.read(buffer)
                                if (read <= 0) break
                                zos.write(buffer, 0, read)
                            }
                        }
                    } finally {
                        zos.closeEntry()
                    }
                    onFileArchived?.invoke(index + 1, total)
                }
            }
            if (outputZip.exists()) {
                outputZip.delete()
            }
            if (!tempZip.renameTo(outputZip)) {
                tempZip.copyTo(outputZip, overwrite = true)
                tempZip.delete()
            }
            return outputZip
        } catch (t: Throwable) {
            tempZip.delete()
            throw t
        }
    }
}
