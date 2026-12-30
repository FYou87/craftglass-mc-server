package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ServerProperties
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerPropertiesStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseExtractsKnownAndUnknownModProperties() {
        val raw = """
            #Minecraft server properties
            #Mon Dec 29 12:00:00 CST 2026
            motd=\u00A7bCraftGlass \u00A7fSMP\: Season 1
            server-port=25570
            gamemode=creative
            difficulty=hard
            max-players=12
            online-mode=false
            pvp=false
            view-distance=10
            simulation-distance=7
            level-name=my_modded_world
            level-seed=-123456789
            allow-nether=false
            white-list=true
            spawn-protection=0
            enable-rcon=true
            rcon.port=25575
            create.kinetic-stress-scale=1.5
        """.trimIndent()

        val props = ServerPropertiesStore.parse(raw)

        assertEquals("§bCraftGlass §fSMP: Season 1", props.motd)
        assertEquals(25570, props.serverPort)
        assertEquals("creative", props.gamemode)
        assertEquals("hard", props.difficulty)
        assertEquals(12, props.maxPlayers)
        assertFalse(props.onlineMode)
        assertFalse(props.pvp)
        assertEquals(10, props.viewDistance)
        assertEquals(7, props.simulationDistance)
        assertEquals("my_modded_world", props.levelName)
        assertEquals("-123456789", props.levelSeed)
        assertFalse(props.allowNether)
        assertTrue(props.whiteList)
        assertEquals(0, props.spawnProtection)

        assertEquals("true", props.extraProperties["enable-rcon"])
        assertEquals("25575", props.extraProperties["rcon.port"])
        assertEquals("1.5", props.extraProperties["create.kinetic-stress-scale"])
    }

    @Test
    fun writePreservesCommentsOrderingAndUnknownKeys() {
        val file = File(tempFolder.root, "server.properties")
        val initial = """
            # Custom header comment
            # Do not remove!

            motd=Original MOTD
            server-port=25565
            # Modpack specific option
            sync-chunk-writes=false
            custom.mod.flag=enabled
            online-mode=true
        """.trimIndent() + "\n"
        file.writeText(initial)

        val parsed = ServerPropertiesStore.read(file)
        val updated = parsed.copy(
            motd = "Updated CraftGlass Server",
            serverPort = 25588,
            onlineMode = false,
            extraProperties = parsed.extraProperties + ("new.mod.option" to "42"),
        )
        ServerPropertiesStore.write(file, updated)

        val writtenText = file.readText()
        assertTrue(writtenText.contains("# Custom header comment"))
        assertTrue(writtenText.contains("# Do not remove!"))
        assertTrue(writtenText.contains("# Modpack specific option"))
        assertTrue(writtenText.contains("sync-chunk-writes=false"))
        assertTrue(writtenText.contains("custom.mod.flag=enabled"))
        assertTrue(writtenText.contains("new.mod.option=42"))

        // Verify key ordering stayed intact (motd before sync-chunk-writes before online-mode)
        val motdIdx = writtenText.indexOf("motd=Updated CraftGlass Server")
        val syncIdx = writtenText.indexOf("sync-chunk-writes=false")
        val onlineIdx = writtenText.indexOf("online-mode=false")
        assertTrue(motdIdx in 0 until syncIdx)
        assertTrue(syncIdx < onlineIdx)

        val reparsed = ServerPropertiesStore.read(file)
        assertEquals("Updated CraftGlass Server", reparsed.motd)
        assertEquals(25588, reparsed.serverPort)
        assertFalse(reparsed.onlineMode)
        assertEquals("false", reparsed.extraProperties["sync-chunk-writes"])
        assertEquals("enabled", reparsed.extraProperties["custom.mod.flag"])
        assertEquals("42", reparsed.extraProperties["new.mod.option"])
    }

    @Test
    fun readMissingFileReturnsDefaults() {
        val missing = File(tempFolder.root, "nonexistent.properties")
        val props = ServerPropertiesStore.read(missing)
        assertEquals(ServerProperties(), props)
    }
}
