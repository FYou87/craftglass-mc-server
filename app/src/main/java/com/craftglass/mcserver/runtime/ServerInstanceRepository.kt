package com.craftglass.mcserver.runtime

import android.content.Context
import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLoader
import com.craftglass.mcserver.model.ServerProperties
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Represents a mod or plugin JAR located in a server's `mods/` or `plugins/` directory.
 */
data class InstalledModFile(
    val fileName: String,
    val displayName: String,
    val absolutePath: String,
    val sizeBytes: Long,
    val enabled: Boolean,
    val folderName: String,
)

/**
 * Persistent repository for [ServerInstance] records, server directories, `eula.txt`,
 * `server.properties`, mods/plugins toggling (`.jar` <-> `.jar.disabled`), and ZIP backups.
 *
 * Persists atomically to `filesDir/servers/instances.json`.
 */
class ServerInstanceRepository(
    private val filesDir: File,
) {
    constructor(context: Context) : this(context.filesDir)

    private val serversRootDir: File = File(filesDir, "servers")
    private val backupsRootDir: File = File(filesDir, "backups")
    private val instancesFile: File = File(serversRootDir, "instances.json")
    private val instancesBackupFile: File = File(serversRootDir, "instances.json.bak")

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val writeMutex = Mutex()

    private val _instances = MutableStateFlow<List<ServerInstance>>(emptyList())
    val instances: StateFlow<List<ServerInstance>> = _instances.asStateFlow()

    init {
        serversRootDir.mkdirs()
        backupsRootDir.mkdirs()
        _instances.value = loadInstancesFromDisk()
    }

    fun getServersRootDirectory(): File {
        if (!serversRootDir.exists()) serversRootDir.mkdirs()
        return serversRootDir
    }

    fun getBackupsDirectory(): File {
        if (!backupsRootDir.exists()) backupsRootDir.mkdirs()
        return backupsRootDir
    }

    fun getAll(): List<ServerInstance> = _instances.value

    fun getById(id: String): ServerInstance? = _instances.value.firstOrNull { it.id == id }

    fun createServerDirectory(instanceId: String): File {
        val safeId = sanitizeId(instanceId)
        val dir = File(getServersRootDirectory(), safeId)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getServerDirectory(instance: ServerInstance): File {
        return if (instance.directoryPath.isNotBlank()) {
            File(instance.directoryPath)
        } else {
            File(getServersRootDirectory(), sanitizeId(instance.id))
        }
    }

    /**
     * Inserts or updates [instance], ensuring its directory path and active mod count are synced,
     * and persists atomically to disk.
     */
    suspend fun saveInstance(instance: ServerInstance): ServerInstance = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = if (instance.directoryPath.isNotBlank()) {
                File(instance.directoryPath).apply { mkdirs() }
            } else {
                createServerDirectory(instance.id)
            }
            val modCount = countEnabledModsAndPlugins(dir)
            val normalized = instance.copy(
                directoryPath = dir.absolutePath,
                installedModCount = if (modCount > 0) modCount else instance.installedModCount,
            )

            val updated = _instances.value.toMutableList()
            val existingIdx = updated.indexOfFirst { it.id == normalized.id }
            if (existingIdx >= 0) {
                updated[existingIdx] = normalized
            } else {
                updated.add(0, normalized)
            }
            persistAtomically(updated)
            _instances.value = updated
            normalized
        }
    }

    suspend fun updateInstance(
        id: String,
        transform: (ServerInstance) -> ServerInstance,
    ): ServerInstance? = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = _instances.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext null
            val transformed = transform(current[idx])
            current[idx] = transformed
            persistAtomically(current)
            _instances.value = current
            transformed
        }
    }

    suspend fun touchLastPlayed(id: String, timestampMs: Long = System.currentTimeMillis()) {
        updateInstance(id) { it.copy(lastPlayedAt = timestampMs) }
    }

    suspend fun deleteInstance(id: String, deleteFiles: Boolean = true): Boolean = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val current = _instances.value.toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext false
            val target = current.removeAt(idx)
            persistAtomically(current)
            _instances.value = current
            if (deleteFiles) {
                val dir = getServerDirectory(target)
                // Safety guard: only recursively delete directories located under serversRootDir
                val rootPath = serversRootDir.canonicalFile.toPath()
                val dirPath = dir.canonicalFile.toPath()
                if (dir.exists() && dirPath.startsWith(rootPath) && dirPath != rootPath) {
                    dir.deleteRecursively()
                }
            }
            true
        }
    }

    /**
     * Writes `eula.txt` in [serverDir].
     */
    fun writeEula(serverDir: File, accepted: Boolean = true): File {
        if (!serverDir.exists()) serverDir.mkdirs()
        val eulaFile = File(serverDir, "eula.txt")
        val timestamp = SimpleDateFormat("EEE MMM dd HH:mm:ss z yyyy", Locale.US).format(Date())
        val content = buildString {
            appendLine("#By changing the setting below to TRUE you are indicating your agreement to our EULA (https://aka.ms/MinecraftEULA).")
            appendLine("#$timestamp")
            appendLine("eula=$accepted")
        }
        val tmp = File(serverDir, "eula.txt.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (!tmp.renameTo(eulaFile)) {
            tmp.copyTo(eulaFile, overwrite = true)
            tmp.delete()
        }
        return eulaFile
    }

    fun isEulaAccepted(serverDir: File): Boolean {
        val eulaFile = File(serverDir, "eula.txt")
        if (!eulaFile.isFile) return false
        return runCatching {
            eulaFile.readLines(StandardCharsets.UTF_8).any { line ->
                val trimmed = line.trim()
                !trimmed.startsWith("#") && trimmed.equals("eula=true", ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    fun readServerProperties(instance: ServerInstance): ServerProperties {
        val file = File(getServerDirectory(instance), "server.properties")
        return ServerPropertiesStore.read(file)
    }

    suspend fun writeServerProperties(instance: ServerInstance, properties: ServerProperties) {
        withContext(Dispatchers.IO) {
            val file = File(getServerDirectory(instance), "server.properties")
            ServerPropertiesStore.write(file, properties)
        }
        if (instance.port != properties.serverPort) {
            updateInstance(instance.id) { it.copy(port = properties.serverPort) }
        }
    }

    /**
     * Lists all enabled (`.jar`) and disabled (`.jar.disabled`) mods and plugins in [serverDir].
     */
    fun listModsAndPlugins(serverDir: File): List<InstalledModFile> {
        val entries = mutableListOf<InstalledModFile>()
        for (folderName in listOf("mods", "plugins")) {
            val dir = File(serverDir, folderName)
            if (!dir.isDirectory) continue
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
            for (file in files) {
                val lower = file.name.lowercase(Locale.US)
                val (enabled, display) = when {
                    lower.endsWith(".jar") -> true to file.name.removeSuffix(".jar")
                    lower.endsWith(".jar.disabled") -> false to file.name.substring(0, file.name.length - ".jar.disabled".length)
                    else -> continue
                }
                entries.add(
                    InstalledModFile(
                        fileName = file.name,
                        displayName = display,
                        absolutePath = file.absolutePath,
                        sizeBytes = file.length(),
                        enabled = enabled,
                        folderName = folderName,
                    )
                )
            }
        }
        return entries.sortedWith(
            compareBy<InstalledModFile> { it.folderName }
                .thenByDescending { it.enabled }
                .thenBy { it.displayName.lowercase(Locale.US) }
        )
    }

    fun countEnabledModsAndPlugins(serverDir: File): Int {
        return listModsAndPlugins(serverDir).count { it.enabled }
    }

    /**
     * Enables or disables a mod/plugin JAR by renaming `<name>.jar` <-> `<name>.jar.disabled`.
     */
    suspend fun setModEnabled(
        instanceId: String?,
        modFile: File,
        enabled: Boolean,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!modFile.isFile) {
            return@withContext Result.failure(IOException("模组/插件文件不存在: ${modFile.name}"))
        }
        val currentName = modFile.name
        val lower = currentName.lowercase(Locale.US)
        val targetName = when {
            enabled && lower.endsWith(".jar.disabled") ->
                currentName.substring(0, currentName.length - ".disabled".length)
            !enabled && lower.endsWith(".jar") ->
                "$currentName.disabled"
            else -> return@withContext Result.success(modFile)
        }
        val targetFile = File(modFile.parentFile, targetName)
        if (targetFile.exists()) {
            return@withContext Result.failure(IOException("目标文件已存在: $targetName"))
        }
        val renamed = modFile.renameTo(targetFile)
        if (!renamed) {
            return@withContext Result.failure(IOException("无法重命名文件: $currentName -> $targetName"))
        }
        if (instanceId != null) {
            refreshModCount(instanceId)
        }
        Result.success(targetFile)
    }

    suspend fun deleteModFile(instanceId: String?, modFile: File): Boolean = withContext(Dispatchers.IO) {
        val deleted = modFile.isFile && modFile.delete()
        if (deleted && instanceId != null) {
            refreshModCount(instanceId)
        }
        deleted
    }

    suspend fun importModFile(
        instance: ServerInstance,
        inputStream: InputStream,
        fileName: String,
    ): Result<File> = withContext(Dispatchers.IO) {
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (cleanName.isEmpty() || !cleanName.lowercase(Locale.US).endsWith(".jar")) {
            return@withContext Result.failure(IllegalArgumentException("仅支持导入 .jar 模组或插件文件"))
        }
        val folderName = if (instance.loader.supportsPlugins && !instance.loader.supportsMods) {
            "plugins"
        } else {
            "mods"
        }
        val targetDir = File(getServerDirectory(instance), folderName).apply { mkdirs() }
        val targetFile = File(targetDir, cleanName)
        try {
            BufferedOutputStream(FileOutputStream(targetFile), 64 * 1024).use { bos ->
                inputStream.copyTo(bos, 64 * 1024)
            }
            refreshModCount(instance.id)
            Result.success(targetFile)
        } catch (t: Throwable) {
            targetFile.delete()
            Result.failure(t)
        }
    }

    suspend fun refreshModCount(instanceId: String): Int {
        val instance = getById(instanceId) ?: return 0
        val count = countEnabledModsAndPlugins(getServerDirectory(instance))
        updateInstance(instanceId) { it.copy(installedModCount = count) }
        return count
    }

    /**
     * Exports either the world directories (`worldOnly = true`) or the complete server directory
     * into a timestamped ZIP archive under `filesDir/backups/` (or [outputFile] if specified).
     */
    suspend fun exportServerBackupZip(
        instance: ServerInstance,
        worldOnly: Boolean = false,
        outputFile: File? = null,
        onProgress: ((archivedCount: Int, totalCount: Int) -> Unit)? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        val serverDir = getServerDirectory(instance)
        if (!serverDir.isDirectory) {
            return@withContext Result.failure(IOException("服务端目录不存在: ${serverDir.absolutePath}"))
        }

        val props = ServerPropertiesStore.read(File(serverDir, "server.properties"))
        val levelName = props.levelName.ifBlank { "world" }

        val targets = if (worldOnly) {
            listOf(
                File(serverDir, levelName),
                File(serverDir, "${levelName}_nether"),
                File(serverDir, "${levelName}_the_end"),
            ).filter { it.exists() }
        } else {
            serverDir.listFiles()
                ?.filter { it.name != ".tmp" }
                .orEmpty()
        }

        if (targets.isEmpty()) {
            return@withContext Result.failure(
                IOException(if (worldOnly) "尚未生成存档目录 ($levelName)" else "服务端目录为空，无法备份")
            )
        }

        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val safeName = sanitizeId(instance.name.ifBlank { instance.id })
        val suffix = if (worldOnly) "world" else "full"
        val destZip = outputFile ?: File(getBackupsDirectory(), "${safeName}-${suffix}-${timestamp}.zip")

        runCatching {
            ArchiveExtractor.createZipArchive(
                baseDir = serverDir,
                targets = targets,
                outputZip = destZip,
                excludedFileNames = setOf("session.lock"),
                onFileArchived = onProgress,
            )
        }
    }

    fun listBackups(): List<File> {
        return getBackupsDirectory().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    }

    fun deleteBackup(backupFile: File): Boolean {
        val rootPath = getBackupsDirectory().canonicalFile.toPath()
        val filePath = backupFile.canonicalFile.toPath()
        return backupFile.isFile && filePath.startsWith(rootPath) && backupFile.delete()
    }

    private fun loadInstancesFromDisk(): List<ServerInstance> {
        val type = object : TypeToken<List<ServerInstance>>() {}.type
        for (candidate in listOf(instancesFile, instancesBackupFile)) {
            if (!candidate.isFile) continue
            val parsed = runCatching {
                val json = candidate.readText(StandardCharsets.UTF_8)
                gson.fromJson<List<ServerInstance>>(json, type)
            }.getOrNull()
            if (parsed != null) {
                return parsed
            }
        }
        return emptyList()
    }

    private fun persistAtomically(list: List<ServerInstance>) {
        if (!serversRootDir.exists()) serversRootDir.mkdirs()
        val json = gson.toJson(list)
        val tmpFile = File(serversRootDir, "instances.json.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(json.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (instancesFile.isFile) {
            runCatching { instancesFile.copyTo(instancesBackupFile, overwrite = true) }
        }
        if (!tmpFile.renameTo(instancesFile)) {
            tmpFile.copyTo(instancesFile, overwrite = true)
            tmpFile.delete()
        }
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return cleaned.ifBlank { "server_${System.currentTimeMillis()}" }.take(64)
    }
}
