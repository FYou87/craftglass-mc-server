package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ConsoleLogLevel

/**
 * Structured events extracted in real time from Minecraft Java Server stdout/stderr lines.
 */
sealed interface ServerLogEvent {
    data class ServerDone(val startupSeconds: Double?) : ServerLogEvent
    data class PlayerJoined(val playerName: String) : ServerLogEvent
    data class PlayerLeft(val playerName: String) : ServerLogEvent
    data object ServerStopping : ServerLogEvent
    data class BindFailed(val message: String) : ServerLogEvent
    data object EulaRequired : ServerLogEvent
    data class TpsSample(val tps: Double) : ServerLogEvent
}

data class ParsedLogLine(
    val level: ConsoleLogLevel,
    val cleanText: String,
    val event: ServerLogEvent?,
)

/**
 * Pure, unit-testable log level classifier and server event detector supporting
 * Vanilla, Paper, Purpur, Fabric, Forge, NeoForge, and Quilt log formats.
 */
object ServerLogParser {

    private val ANSI_REGEX = Regex("\u001B\\[[;\\d]*[ -/]*[@-~]")
    private val MC_SECTION_COLOR_REGEX = Regex("§[0-9a-fk-orA-FK-OR]")

    private val LEVEL_ERROR_REGEX = Regex(
        """(?i)(?:\b(?:ERROR|FATAL|SEVERE)\b|/(?:ERROR|FATAL|SEVERE)\]|^\s*Caused by:|^\s*at\s+[\w.$]+\([\w.]+:\d+\)|Exception(?::|\s|$))"""
    )
    private val LEVEL_WARN_REGEX = Regex(
        """(?i)(?:\b(?:WARN|WARNING)\b|/(?:WARN|WARNING)\])"""
    )

    // Matches: Done (12.345s)! For help, type "help"  (also localized or slightly altered)
    private val DONE_REGEX = Regex(
        """Done\s*\(\s*([0-9]+(?:[.,][0-9]+)?)s\s*\)!\s*For help""",
        RegexOption.IGNORE_CASE,
    )

    // Matches standard & Paper/Spigot/Fabric/Forge join/leave messages after log prefix
    // e.g. "[12:00:01 INFO]: Steve joined the game"
    // e.g. "[12:00:01] [Server thread/INFO] [minecraft/MinecraftServer]: Steve joined the game"
    // e.g. "[12:00:01 INFO]: Steve (formerly known as OldSteve) joined the game"
    private val PLAYER_JOIN_REGEX = Regex(
        """(?:^|:\s+)([A-Za-z0-9_]{1,16})(?:\s+\(formerly known as [^)]+\))?\s+joined the game\s*$"""
    )
    private val PLAYER_LEAVE_REGEX = Regex(
        """(?:^|:\s+)([A-Za-z0-9_]{1,16})\s+left the game\s*$"""
    )

    private val STOPPING_REGEX = Regex(
        """(?:^|:\s+)Stopping (?:the )?server\b""",
        RegexOption.IGNORE_CASE,
    )

    private val BIND_FAILED_REGEX = Regex(
        """FAILED TO BIND TO PORT|Perhaps a server is already running on that port|Address already in use""",
        RegexOption.IGNORE_CASE,
    )

    private val EULA_REQUIRED_REGEX = Regex(
        """You need to agree to the EULA|Failed to load eula\.txt""",
        RegexOption.IGNORE_CASE,
    )

    // Paper/Spigot /tps command output: "TPS from last 1m, 5m, 15m: *20.0, 20.0, 20.0"
    private val TPS_REGEX = Regex(
        """TPS from last [^:]+:\s*\*?([0-9]+(?:\.[0-9]+)?)""",
        RegexOption.IGNORE_CASE,
    )

    fun stripFormatting(raw: String): String {
        val noAnsi = ANSI_REGEX.replace(raw, "")
        return MC_SECTION_COLOR_REGEX.replace(noAnsi, "")
    }

    fun detectLevel(cleanText: String): ConsoleLogLevel {
        return when {
            LEVEL_ERROR_REGEX.containsMatchIn(cleanText) -> ConsoleLogLevel.ERROR
            LEVEL_WARN_REGEX.containsMatchIn(cleanText) -> ConsoleLogLevel.WARN
            else -> ConsoleLogLevel.INFO
        }
    }

    fun parse(rawLine: String): ParsedLogLine {
        val clean = stripFormatting(rawLine).trimEnd('\r', '\n')
        val level = detectLevel(clean)
        val event = detectEvent(clean)
        return ParsedLogLine(
            level = if (event is ServerLogEvent.BindFailed || event is ServerLogEvent.EulaRequired) {
                ConsoleLogLevel.ERROR
            } else {
                level
            },
            cleanText = clean,
            event = event,
        )
    }

    fun detectEvent(cleanText: String): ServerLogEvent? {
        DONE_REGEX.find(cleanText)?.let { match ->
            val seconds = match.groupValues[1].replace(',', '.').toDoubleOrNull()
            return ServerLogEvent.ServerDone(seconds)
        }

        PLAYER_JOIN_REGEX.find(cleanText)?.let { match ->
            val name = match.groupValues[1]
            if (name.isNotBlank()) return ServerLogEvent.PlayerJoined(name)
        }

        PLAYER_LEAVE_REGEX.find(cleanText)?.let { match ->
            val name = match.groupValues[1]
            if (name.isNotBlank()) return ServerLogEvent.PlayerLeft(name)
        }

        if (STOPPING_REGEX.containsMatchIn(cleanText)) {
            return ServerLogEvent.ServerStopping
        }

        if (BIND_FAILED_REGEX.containsMatchIn(cleanText)) {
            return ServerLogEvent.BindFailed(cleanText)
        }

        if (EULA_REQUIRED_REGEX.containsMatchIn(cleanText)) {
            return ServerLogEvent.EulaRequired
        }

        TPS_REGEX.find(cleanText)?.let { match ->
            val tps = match.groupValues[1].toDoubleOrNull()
            if (tps != null) return ServerLogEvent.TpsSample(tps.coerceIn(0.0, 20.0))
        }

        return null
    }
}
