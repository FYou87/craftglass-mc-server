package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ConsoleLogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLogParserTest {

    @Test
    fun parsesStartupDoneAcrossVanillaPaperAndForge() {
        val paperLine = "\u001B[32m[12:34:56 INFO]: Done (8.421s)! For help, type \"help\"\u001B[0m"
        val parsedPaper = ServerLogParser.parse(paperLine)
        assertEquals(ConsoleLogLevel.INFO, parsedPaper.level)
        assertEquals(ServerLogEvent.ServerDone(8.421), parsedPaper.event)
        assertEquals("[12:34:56 INFO]: Done (8.421s)! For help, type \"help\"", parsedPaper.cleanText)

        val forgeLine = "[12:34:56] [Server thread/INFO] [minecraft/DedicatedServer]: Done (24,5s)! For help, type \"help\""
        val parsedForge = ServerLogParser.parse(forgeLine)
        assertEquals(ServerLogEvent.ServerDone(24.5), parsedForge.event)
    }

    @Test
    fun parsesPlayerJoinAndLeaveEvents() {
        val join1 = ServerLogParser.parse("[15:10:02 INFO]: Steve joined the game")
        assertEquals(ServerLogEvent.PlayerJoined("Steve"), join1.event)

        val join2 = ServerLogParser.parse(
            "[15:10:05] [Server thread/INFO] [minecraft/MinecraftServer]: §eAlex_2026 (formerly known as OldAlex) joined the game"
        )
        assertEquals(ServerLogEvent.PlayerJoined("Alex_2026"), join2.event)

        val leave = ServerLogParser.parse("[15:12:33] [Server thread/INFO]: Steve left the game")
        assertEquals(ServerLogEvent.PlayerLeft("Steve"), leave.event)
    }

    @Test
    fun classifiesWarnErrorStackTraceAndSpecialEvents() {
        val warn = ServerLogParser.parse("[12:00:01] [Server thread/WARN]: Can't keep up! Is the server overloaded?")
        assertEquals(ConsoleLogLevel.WARN, warn.level)
        assertNull(warn.event)

        val error = ServerLogParser.parse("[12:00:02] [Server thread/ERROR]: Encountered an unexpected exception")
        assertEquals(ConsoleLogLevel.ERROR, error.level)

        val stack = ServerLogParser.parse("\tat net.minecraft.server.MinecraftServer.runServer(MinecraftServer.java:681)")
        assertEquals(ConsoleLogLevel.ERROR, stack.level)

        val bindFail = ServerLogParser.parse("[12:00:03 WARN]: **** FAILED TO BIND TO PORT!")
        assertEquals(ConsoleLogLevel.ERROR, bindFail.level)
        assertTrue(bindFail.event is ServerLogEvent.BindFailed)

        val eula = ServerLogParser.parse("[12:00:04 INFO]: You need to agree to the EULA in order to run the server.")
        assertEquals(ConsoleLogLevel.ERROR, eula.level)
        assertEquals(ServerLogEvent.EulaRequired, eula.event)

        val stopping = ServerLogParser.parse("[12:00:05 INFO]: Stopping the server")
        assertEquals(ServerLogEvent.ServerStopping, stopping.event)

        val tps = ServerLogParser.parse("[12:01:00 INFO]: TPS from last 1m, 5m, 15m: *19.8, 20.0, 20.0")
        assertEquals(ServerLogEvent.TpsSample(19.8), tps.event)
    }
}
