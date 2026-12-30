package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLoader
import com.craftglass.mcserver.model.ServerProperties
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile

class ServerInstanceRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun crudPersistsAtomicallyAcrossRepositoryRestarts() = runTest {
        val repo1 = ServerInstanceRepository(tempFolder.root)
        val instance = ServerInstance(
            id = "fabric-smp-1",
            name = "Fabric 联机服",
            mcVersion = "1.21.1",
            loader = ServerLoader.FABRIC,
            requiredJavaVersion = 21,
            port = 25565,
        )

        val saved = repo1.saveInstance(instance)
        assertTrue(File(saved.directoryPath).isDirectory)
        assertEquals(1, repo1.instances.value.size)

        // Update & touch last played
        repo1.touchLastPlayed("fabric-smp-1", 1_700_000_000_000L)
        val reloadedRepo = ServerInstanceRepository(tempFolder.root)
        val reloaded = reloadedRepo.getById("fabric-smp-1")
        assertNotNull(reloaded)
        assertEquals("Fabric 联机服", reloaded?.name)
        assertEquals(1_700_000_000_000L, reloaded?.lastPlayedAt)

        // Delete with files
        val dir = File(saved.directoryPath)
        assertTrue(reloadedRepo.deleteInstance("fabric-smp-1", deleteFiles = true))
        assertNull(reloadedRepo.getById("fabric-smp-1"))
        assertFalse(dir.exists())
    }

    @Test
    fun recoversFromCorruptedInstancesJsonUsingBackup() = runTest {
        val repo = ServerInstanceRepository(tempFolder.root)
        repo.saveInstance(ServerInstance(id = "s1", name = "First", mcVersion = "1.20.4"))
        repo.saveInstance(ServerInstance(id = "s2", name = "Second", mcVersion = "1.21.1"))

        // Corrupt primary instances.json
        val primary = File(tempFolder.root, "servers/instances.json")
        primary.writeText("{ broken json !!!")

        val recovered = ServerInstanceRepository(tempFolder.root)
        assertTrue(recovered.getAll().isNotEmpty())
        assertNotNull(recovered.getById("s1"))
    }

    @Test
    fun managesEulaServerPropertiesAndModEnableDisableToggle() = runTest {
        val repo = ServerInstanceRepository(tempFolder.root)
        val saved = repo.saveInstance(
            ServerInstance(
                id = "modded-1",
                name = "Modpack",
                mcVersion = "1.20.1",
                loader = ServerLoader.FABRIC,
                port = 25565,
            )
        )
        val serverDir = repo.getServerDirectory(saved)

        // EULA
        assertFalse(repo.isEulaAccepted(serverDir))
        repo.writeEula(serverDir, accepted = true)
        assertTrue(repo.isEulaAccepted(serverDir))

        // server.properties syncs port to instance
        repo.writeServerProperties(
            saved,
            ServerProperties(motd = "Hello LAN", serverPort = 25599, maxPlayers = 8),
        )
        assertEquals(25599, repo.getById(saved.id)?.port)
        assertEquals("Hello LAN", repo.readServerProperties(saved).motd)

        // Import mod -> goes into mods/ for Fabric
        val imported = repo.importModFile(
            instance = saved,
            inputStream = ByteArrayInputStream("fake-jar-bytes".toByteArray()),
            fileName = "lithium-fabric.jar",
        ).getOrThrow()
        assertEquals("mods", imported.parentFile?.name)
        assertEquals(1, repo.getById(saved.id)?.installedModCount)

        // Disable mod (.jar -> .jar.disabled)
        val disabledFile = repo.setModEnabled(saved.id, imported, enabled = false).getOrThrow()
        assertEquals("lithium-fabric.jar.disabled", disabledFile.name)
        assertEquals(0, repo.getById(saved.id)?.installedModCount)

        val listed = repo.listModsAndPlugins(serverDir)
        assertEquals(1, listed.size)
        assertFalse(listed.first().enabled)
        assertEquals("lithium-fabric", listed.first().displayName)

        // Re-enable mod (.jar.disabled -> .jar)
        val reenabledFile = repo.setModEnabled(saved.id, disabledFile, enabled = true).getOrThrow()
        assertEquals("lithium-fabric.jar", reenabledFile.name)
        assertEquals(1, repo.getById(saved.id)?.installedModCount)
    }

    @Test
    fun exportsWorldOnlyAndFullServerBackupZipExcludingSessionLock() = runTest {
        val repo = ServerInstanceRepository(tempFolder.root)
        val saved = repo.saveInstance(
            ServerInstance(
                id = "backup-srv",
                name = "Backup World",
                mcVersion = "1.21.1",
                loader = ServerLoader.PAPER,
            )
        )
        val dir = repo.getServerDirectory(saved)
        File(dir, "server.properties").writeText("level-name=myworld\nserver-port=25565\n")
        File(dir, "myworld/level.dat").apply {
            parentFile?.mkdirs()
            writeText("level-data")
        }
        File(dir, "myworld/session.lock").writeText("locked")
        File(dir, "plugins/essentials.jar").apply {
            parentFile?.mkdirs()
            writeText("plugin")
        }

        // World-only backup
        val worldZip = repo.exportServerBackupZip(saved, worldOnly = true).getOrThrow()
        assertTrue(worldZip.isFile)
        ZipFile(worldZip).use { zf ->
            val names = zf.entries().toList().map { it.name }.toSet()
            assertTrue("myworld/level.dat" in names)
            assertFalse("myworld/session.lock" in names)
            assertFalse("plugins/essentials.jar" in names)
        }

        // Full server backup
        val fullZip = repo.exportServerBackupZip(saved, worldOnly = false).getOrThrow()
        assertTrue(fullZip.isFile)
        ZipFile(fullZip).use { zf ->
            val names = zf.entries().toList().map { it.name }.toSet()
            assertTrue("myworld/level.dat" in names)
            assertTrue("plugins/essentials.jar" in names)
            assertTrue("server.properties" in names)
            assertFalse("myworld/session.lock" in names)
        }
    }
}
