package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ServerProperties
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Parses and writes Minecraft `server.properties` while faithfully preserving existing comments,
 * blank lines, key ordering, and unknown / mod-specific properties.
 */
object ServerPropertiesStore {

    private const val KEY_MOTD = "motd"
    private const val KEY_SERVER_PORT = "server-port"
    private const val KEY_GAMEMODE = "gamemode"
    private const val KEY_DIFFICULTY = "difficulty"
    private const val KEY_MAX_PLAYERS = "max-players"
    private const val KEY_ONLINE_MODE = "online-mode"
    private const val KEY_PVP = "pvp"
    private const val KEY_VIEW_DISTANCE = "view-distance"
    private const val KEY_SIMULATION_DISTANCE = "simulation-distance"
    private const val KEY_LEVEL_NAME = "level-name"
    private const val KEY_LEVEL_SEED = "level-seed"
    private const val KEY_ALLOW_NETHER = "allow-nether"
    private const val KEY_WHITE_LIST = "white-list"
    private const val KEY_SPAWN_PROTECTION = "spawn-protection"

    private val KNOWN_KEYS = setOf(
        KEY_MOTD,
        KEY_SERVER_PORT,
        KEY_GAMEMODE,
        KEY_DIFFICULTY,
        KEY_MAX_PLAYERS,
        KEY_ONLINE_MODE,
        KEY_PVP,
        KEY_VIEW_DISTANCE,
        KEY_SIMULATION_DISTANCE,
        KEY_LEVEL_NAME,
        KEY_LEVEL_SEED,
        KEY_ALLOW_NETHER,
        KEY_WHITE_LIST,
        KEY_SPAWN_PROTECTION,
    )

    fun read(file: File): ServerProperties {
        if (!file.exists() || !file.isFile) return ServerProperties()
        val content = file.readText(StandardCharsets.UTF_8)
        return parse(content)
    }

    fun parse(content: String): ServerProperties {
        val rawMap = LinkedHashMap<String, String>()
        for (line in content.lineSequence()) {
            val entry = parseLine(line) ?: continue
            rawMap[entry.first] = entry.second
        }

        val defaults = ServerProperties()
        val extras = LinkedHashMap<String, String>()
        for ((k, v) in rawMap) {
            if (k !in KNOWN_KEYS) {
                extras[k] = v
            }
        }

        return ServerProperties(
            motd = rawMap[KEY_MOTD] ?: defaults.motd,
            serverPort = rawMap[KEY_SERVER_PORT]?.toIntOrNull()?.coerceIn(1, 65535)
                ?: defaults.serverPort,
            gamemode = rawMap[KEY_GAMEMODE]?.ifBlank { defaults.gamemode } ?: defaults.gamemode,
            difficulty = rawMap[KEY_DIFFICULTY]?.ifBlank { defaults.difficulty }
                ?: defaults.difficulty,
            maxPlayers = rawMap[KEY_MAX_PLAYERS]?.toIntOrNull()?.coerceAtLeast(1)
                ?: defaults.maxPlayers,
            onlineMode = rawMap[KEY_ONLINE_MODE]?.toBooleanStrictOrNull() ?: defaults.onlineMode,
            pvp = rawMap[KEY_PVP]?.toBooleanStrictOrNull() ?: defaults.pvp,
            viewDistance = rawMap[KEY_VIEW_DISTANCE]?.toIntOrNull()?.coerceIn(2, 32)
                ?: defaults.viewDistance,
            simulationDistance = rawMap[KEY_SIMULATION_DISTANCE]?.toIntOrNull()?.coerceIn(2, 32)
                ?: defaults.simulationDistance,
            levelName = rawMap[KEY_LEVEL_NAME]?.ifBlank { defaults.levelName }
                ?: defaults.levelName,
            levelSeed = rawMap[KEY_LEVEL_SEED] ?: defaults.levelSeed,
            allowNether = rawMap[KEY_ALLOW_NETHER]?.toBooleanStrictOrNull()
                ?: defaults.allowNether,
            whiteList = rawMap[KEY_WHITE_LIST]?.toBooleanStrictOrNull() ?: defaults.whiteList,
            spawnProtection = rawMap[KEY_SPAWN_PROTECTION]?.toIntOrNull()?.coerceAtLeast(0)
                ?: defaults.spawnProtection,
            extraProperties = extras,
        )
    }

    /**
     * Converts [properties] into `server.properties` text.
     * When [existingContent] is provided, comments, blank lines, ordering, and untouched
     * mod-specific properties from [existingContent] are preserved verbatim.
     */
    fun serialize(properties: ServerProperties, existingContent: String? = null): String {
        val desiredValues = toPropertyMap(properties)
        val writtenKeys = HashSet<String>()
        val outputLines = mutableListOf<String>()

        if (existingContent != null && existingContent.isNotBlank()) {
            val lines = existingContent.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            // Drop trailing empty split element produced by final newline
            val effectiveLines = if (lines.isNotEmpty() && lines.last().isEmpty()) {
                lines.dropLast(1)
            } else {
                lines
            }

            for (line in effectiveLines) {
                val parsed = parseLine(line)
                if (parsed == null) {
                    outputLines.add(line)
                    continue
                }
                val key = parsed.first
                if (desiredValues.containsKey(key)) {
                    if (writtenKeys.add(key)) {
                        outputLines.add("${escapeKey(key)}=${escapeValue(desiredValues.getValue(key))}")
                    }
                } else {
                    // Preserve unknown keys that were already on disk even if not in extraProperties
                    if (writtenKeys.add(key)) {
                        outputLines.add(line)
                    }
                }
            }
        } else {
            outputLines.add("#Minecraft server properties")
            outputLines.add("#Generated by CraftGlass MC Server")
        }

        for ((key, value) in desiredValues) {
            if (key !in writtenKeys) {
                outputLines.add("${escapeKey(key)}=${escapeValue(value)}")
            }
        }

        return outputLines.joinToString(separator = "\n", postfix = "\n")
    }

    fun write(file: File, properties: ServerProperties) {
        file.parentFile?.mkdirs()
        val existing = if (file.exists() && file.isFile) {
            runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()
        } else {
            null
        }
        val serialized = serialize(properties, existing)
        val tmpFile = File(file.parentFile, "${file.name}.tmp")
        tmpFile.writeText(serialized, StandardCharsets.UTF_8)
        if (!tmpFile.renameTo(file)) {
            tmpFile.copyTo(file, overwrite = true)
            tmpFile.delete()
        }
    }

    private fun toPropertyMap(p: ServerProperties): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        map[KEY_MOTD] = p.motd
        map[KEY_SERVER_PORT] = p.serverPort.coerceIn(1, 65535).toString()
        map[KEY_GAMEMODE] = p.gamemode
        map[KEY_DIFFICULTY] = p.difficulty
        map[KEY_MAX_PLAYERS] = p.maxPlayers.coerceAtLeast(1).toString()
        map[KEY_ONLINE_MODE] = p.onlineMode.toString()
        map[KEY_PVP] = p.pvp.toString()
        map[KEY_VIEW_DISTANCE] = p.viewDistance.coerceIn(2, 32).toString()
        map[KEY_SIMULATION_DISTANCE] = p.simulationDistance.coerceIn(2, 32).toString()
        map[KEY_LEVEL_NAME] = p.levelName
        map[KEY_LEVEL_SEED] = p.levelSeed
        map[KEY_ALLOW_NETHER] = p.allowNether.toString()
        map[KEY_WHITE_LIST] = p.whiteList.toString()
        map[KEY_SPAWN_PROTECTION] = p.spawnProtection.coerceAtLeast(0).toString()
        for ((k, v) in p.extraProperties) {
            if (k.isNotBlank() && k !in KNOWN_KEYS) {
                map[k.trim()] = v
            }
        }
        return map
    }

    private fun parseLine(line: String): Pair<String, String>? {
        val trimmedStart = line.trimStart()
        if (trimmedStart.isEmpty() || trimmedStart.startsWith("#") || trimmedStart.startsWith("!")) {
            return null
        }

        // Find first unescaped '=' or ':' separator
        var sepIndex = -1
        var escaped = false
        for (i in trimmedStart.indices) {
            val ch = trimmedStart[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
                continue
            }
            if (ch == '=' || ch == ':') {
                sepIndex = i
                break
            }
        }

        if (sepIndex <= 0) return null
        val key = unescapeProperties(trimmedStart.substring(0, sepIndex).trim())
        if (key.isEmpty()) return null
        val rawValue = trimmedStart.substring(sepIndex + 1).trimStart()
        val value = unescapeProperties(rawValue)
        return key to value
    }

    internal fun escapeKey(key: String): String = buildString(key.length) {
        for (ch in key) {
            when (ch) {
                '\\', '=', ':', ' ' -> {
                    append('\\')
                    append(ch)
                }
                else -> append(ch)
            }
        }
    }

    internal fun escapeValue(value: String): String = buildString(value.length) {
        for (i in value.indices) {
            val ch = value[i]
            when (ch) {
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                ' ' -> {
                    if (i == 0) append("\\ ") else append(' ')
                }
                else -> append(ch)
            }
        }
    }

    internal fun unescapeProperties(input: String): String {
        if (!input.contains('\\')) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '\\' && i + 1 < input.length) {
                val next = input[i + 1]
                when (next) {
                    'n' -> {
                        sb.append('\n')
                        i += 2
                    }
                    'r' -> {
                        sb.append('\r')
                        i += 2
                    }
                    't' -> {
                        sb.append('\t')
                        i += 2
                    }
                    'u' -> {
                        if (i + 5 < input.length) {
                            val hex = input.substring(i + 2, i + 6)
                            val code = hex.toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append("\\u")
                                i += 2
                            }
                        } else {
                            sb.append("\\u")
                            i += 2
                        }
                    }
                    else -> {
                        sb.append(next)
                        i += 2
                    }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}
