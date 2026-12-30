package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ServerLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MrpackParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val parser = MrpackParser()

    @Test
    fun `parseIndexJson resolves Fabric dependencies and filters client-only mods`() {
        val indexJson = """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "2.4.0",
              "name": "CraftGlass Performance Pack",
              "summary": "Fast Fabric server pack",
              "dependencies": {
                "minecraft": "1.21.4",
                "fabric-loader": "0.16.10"
              },
              "files": [
                {
                  "path": "mods/lithium-fabric-0.14.7.jar",
                  "hashes": { "sha1": "aaa111", "sha512": "bbb222" },
                  "env": { "client": "required", "server": "required" },
                  "downloads": ["https://cdn.modrinth.com/data/gvQqBUqZ/versions/1/lithium.jar"],
                  "fileSize": 512000
                },
                {
                  "path": "mods/iris-shaders.jar",
                  "hashes": { "sha1": "ccc333" },
                  "env": { "client": "required", "server": "unsupported" },
                  "downloads": ["https://cdn.modrinth.com/data/YL57xq9U/versions/1/iris.jar"],
                  "fileSize": 800000
                },
                {
                  "path": "mods/voicechat-fabric.jar",
                  "hashes": { "sha1": "ddd444" },
                  "env": { "client": "optional", "server": "optional" },
                  "downloads": ["https://cdn.modrinth.com/data/9eGKb6K1/versions/1/voicechat.jar"],
                  "fileSize": 400000
                },
                {
                  "path": "mods/ferritecore.jar",
                  "hashes": { "sha1": "eee555" },
                  "downloads": ["https://cdn.modrinth.com/data/uXXizFIs/versions/1/ferritecore.jar"],
                  "fileSize": 120000
                }
              ]
            }
        """.trimIndent()

        val manifest = parser.parseIndexJson(indexJson)

        assertEquals("CraftGlass Performance Pack", manifest.name)
        assertEquals("2.4.0", manifest.versionId)
        assertEquals("1.21.4", manifest.dependencies.minecraft)
        assertEquals(ServerLoader.FABRIC, manifest.dependencies.loader)
        assertEquals("0.16.10", manifest.dependencies.loaderVersion)
        assertEquals(21, manifest.requiredJavaVersion)

        assertEquals(4, manifest.allFiles.size)
        assertEquals(3, manifest.serverFiles.size)
        assertEquals(1, manifest.skippedClientOnlyCount)
        assertFalse(manifest.serverFiles.any { it.path.contains("iris-shaders") })
        assertTrue(manifest.serverFiles.any { it.path == "mods/lithium-fabric-0.14.7.jar" })
        assertTrue(manifest.serverFiles.any { it.path == "mods/voicechat-fabric.jar" })
        assertTrue(manifest.serverFiles.any { it.path == "mods/ferritecore.jar" })
    }

    @Test
    fun `parseIndexJson resolves Forge, NeoForge, Quilt, and Vanilla dependencies with Java 17 vs 21`() {
        val forgeManifest = parser.parseIndexJson(
            """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.0",
              "name": "Forge 1.20.1 Pack",
              "dependencies": { "minecraft": "1.20.1", "forge": "47.3.0" },
              "files": []
            }
            """.trimIndent(),
        )
        assertEquals(ServerLoader.FORGE, forgeManifest.dependencies.loader)
        assertEquals("47.3.0", forgeManifest.dependencies.loaderVersion)
        assertEquals(17, forgeManifest.requiredJavaVersion)

        val neoForgeManifest = parser.parseIndexJson(
            """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.0",
              "name": "NeoForge 1.21.1 Pack",
              "dependencies": { "minecraft": "1.21.1", "neoforge": "21.1.120" },
              "files": []
            }
            """.trimIndent(),
        )
        assertEquals(ServerLoader.NEOFORGE, neoForgeManifest.dependencies.loader)
        assertEquals("21.1.120", neoForgeManifest.dependencies.loaderVersion)
        assertEquals(21, neoForgeManifest.requiredJavaVersion)

        val quiltManifest = parser.parseIndexJson(
            """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.0",
              "name": "Quilt 1.20.4 Pack",
              "dependencies": { "minecraft": "1.20.4", "quilt-loader": "0.26.4" },
              "files": []
            }
            """.trimIndent(),
        )
        assertEquals(ServerLoader.QUILT, quiltManifest.dependencies.loader)
        assertEquals("0.26.4", quiltManifest.dependencies.loaderVersion)
        assertEquals(17, quiltManifest.requiredJavaVersion)

        val vanillaModernManifest = parser.parseIndexJson(
            """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.0",
              "name": "Modern 26.4.1 Pack",
              "dependencies": { "minecraft": "26.4.1" },
              "files": []
            }
            """.trimIndent(),
        )
        assertEquals(ServerLoader.VANILLA, vanillaModernManifest.dependencies.loader)
        assertEquals(21, vanillaModernManifest.requiredJavaVersion)
    }

    @Test
    fun `detectRequiredJavaVersion accurately maps MC versions including 1_20_4 vs 1_20_5 and 26_x`() {
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("1.16.5"))
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("1.18.2"))
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("1.19.4"))
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("1.20.1"))
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("1.20.4"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("1.20.5"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("1.20.6"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("1.21"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("1.21.4"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("1.21.11"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("26.1.2"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("26.4.1"))
        assertEquals(21, McVersionUtils.detectRequiredJavaVersion("24w14a"))
        assertEquals(17, McVersionUtils.detectRequiredJavaVersion("23w40a"))
    }

    @Test
    fun `zip-slip path traversal attempts are blocked in both parseIndexJson and resolveSafePath`() {
        val baseDir = tempFolder.newFolder("server-root")

        val maliciousPaths = listOf(
            "../outside.jar",
            "mods/../../outside.jar",
            "mods\\..\\..\\evil.sh",
            "/etc/passwd",
            "C:\\Windows\\System32\\evil.dll",
            "mods/bad\u0000name.jar",
            "",
        )

        for (badPath in maliciousPaths) {
            try {
                parser.resolveSafePath(baseDir, badPath)
                fail("Expected SecurityException for malicious path: $badPath")
            } catch (_: SecurityException) {
                // Expected
            }
        }

        // Manifest containing path traversal must also throw SecurityException
        val maliciousJson = """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.0",
              "name": "Evil Pack",
              "dependencies": { "minecraft": "1.21.1", "fabric-loader": "0.16.0" },
              "files": [
                { "path": "../../escaped.jar", "downloads": ["https://cdn.modrinth.com/a.jar"] }
              ]
            }
        """.trimIndent()
        try {
            parser.parseIndexJson(maliciousJson)
            fail("Expected SecurityException for malicious path in modrinth.index.json")
        } catch (_: SecurityException) {
            // Expected
        }

        // Legitimate nested paths must resolve safely inside baseDir
        val valid = parser.resolveSafePath(baseDir, "config/create/server.toml")
        assertTrue(valid.canonicalPath.startsWith(baseDir.canonicalPath + File.separator))
    }

    @Test
    fun `parseFromArchive reads modrinth_index_json from mrpack zip`() {
        val archive = File(tempFolder.root, "sample.mrpack")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("modrinth.index.json"))
            val content = """
                {
                  "formatVersion": 1,
                  "game": "minecraft",
                  "versionId": "3.0",
                  "name": "Archive Test Pack",
                  "dependencies": { "minecraft": "1.20.4", "fabric-loader": "0.15.11" },
                  "files": []
                }
            """.trimIndent()
            zos.write(content.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        val parsed = parser.parseFromArchive(archive)
        assertEquals("Archive Test Pack", parsed.name)
        assertEquals("1.20.4", parsed.dependencies.minecraft)
        assertEquals(17, parsed.requiredJavaVersion)
    }

    @Test
    fun `parseIndexJson skips client-only resourcepacks and shaderpacks even when env server is required`() {
        val indexJson = """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "2.3-Fix",
              "name": "Zombie Invade 100 Days",
              "dependencies": { "minecraft": "1.20.1", "forge": "47.4.10" },
              "files": [
                {
                  "path": "mods/tacz-1.20.1.jar",
                  "env": { "client": "required", "server": "required" },
                  "downloads": ["https://cdn.modrinth.com/data/a/versions/1/tacz.jar"]
                },
                {
                  "path": "resourcepacks/[1.20.1]ProgrammerArtFix-rv3.1.zip",
                  "env": { "client": "required", "server": "required" },
                  "downloads": ["https://cdn.modrinth.com/data/d1nRD7RG/versions/PNK9uliZ/%5B1.20.1%5DProgrammerArtFix-rv3.1.zip"]
                },
                {
                  "path": "shaderpacks/ComplementaryReimagined.zip",
                  "downloads": ["https://cdn.modrinth.com/data/b/versions/1/shader.zip"]
                }
              ]
            }
        """.trimIndent()

        val manifest = parser.parseIndexJson(indexJson)
        assertEquals(3, manifest.allFiles.size)
        assertEquals(1, manifest.serverFiles.size)
        assertEquals(2, manifest.skippedClientOnlyCount)
        assertEquals("mods/tacz-1.20.1.jar", manifest.serverFiles.single().path)
    }
}
