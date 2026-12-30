package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.InstallStage
import com.craftglass.mcserver.model.JreVersion
import com.craftglass.mcserver.model.ModpackSummary
import com.craftglass.mcserver.model.ModpackVersion
import com.craftglass.mcserver.model.ServerCoreOption
import com.craftglass.mcserver.model.ServerLaunchMode
import com.craftglass.mcserver.model.ServerLoader
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModpackInstallerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var serversRoot: File
    private lateinit var installer: ModpackInstaller

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        baseUrl = server.url("").toString().trimEnd('/')
        serversRoot = tempFolder.newFolder("servers")

        val endpoints = MirrorEndpointResolver(
            modrinthApiBase = "$baseUrl/modrinth-official/v2",
            mcimModrinthApiBase = "$baseUrl/modrinth-mirror/v2",
            modrinthCdnBase = "$baseUrl/cdn-official",
            mcimCdnBase = "$baseUrl/cdn-mirror",
            fabricMetaBase = "$baseUrl/fabric/v2",
            bmclapiBase = "$baseUrl/bmcl",
            forgeMavenBase = "$baseUrl/forge-maven",
            neoForgeMavenBase = "$baseUrl/neoforge-maven",
        )
        installer = ModpackInstaller(
            serversRootDir = serversRoot,
            endpoints = endpoints,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `installModpack downloads mrpack with mirror fallback, skips client mods, extracts overrides, and installs Fabric jar`() = runTest {
        val lithiumBytes = "fake-lithium-mod-jar-binary".toByteArray(StandardCharsets.UTF_8)
        val lithiumSha1 = sha1Hex(lithiumBytes)
        val fabricJarBytes = "fake-fabric-server-launch-jar".toByteArray(StandardCharsets.UTF_8)

        val indexJson = """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "1.2.0",
              "name": "Test Fabric SMP",
              "summary": "Integration test pack",
              "dependencies": {
                "minecraft": "1.21.4",
                "fabric-loader": "0.16.10"
              },
              "files": [
                {
                  "path": "mods/lithium.jar",
                  "hashes": { "sha1": "$lithiumSha1" },
                  "env": { "client": "required", "server": "required" },
                  "downloads": ["$baseUrl/cdn-official/data/lithium/1/lithium.jar"],
                  "fileSize": ${lithiumBytes.size}
                },
                {
                  "path": "mods/iris-client-only.jar",
                  "hashes": { "sha1": "unused" },
                  "env": { "client": "required", "server": "unsupported" },
                  "downloads": ["$baseUrl/cdn-official/data/iris/1/iris.jar"],
                  "fileSize": 100
                }
              ]
            }
        """.trimIndent()

        val mrpackBytes = buildZipBytes(
            mapOf(
                "modrinth.index.json" to indexJson.toByteArray(StandardCharsets.UTF_8),
                "overrides/config/pack.toml" to "mode = \"client\"".toByteArray(StandardCharsets.UTF_8),
                "server-overrides/config/pack.toml" to "mode = \"server\"".toByteArray(StandardCharsets.UTF_8),
                "overrides/config/shared.txt" to "hello".toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val mrpackSha1 = sha1Hex(mrpackBytes)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    // Simulate mirror returning 502, forcing automatic fallback to official CDN
                    "/cdn-mirror/data/pack/1/test.mrpack" -> MockResponse().setResponseCode(502)
                    "/cdn-official/data/pack/1/test.mrpack" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(mrpackBytes))
                    "/cdn-mirror/data/lithium/1/lithium.jar" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(lithiumBytes))
                    "/bmcl/fabric-meta/v2/versions/installer" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""[{"version":"1.0.1","stable":true}]""")
                    "/fabric/v2/versions/loader/1.21.4/0.16.10/1.0.1/server/jar" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(fabricJarBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val summary = ModpackSummary(
            id = "pack123",
            slug = "test-fabric-smp",
            title = "Test Fabric SMP",
            description = "Integration test pack",
        )
        val version = ModpackVersion(
            id = "ver123",
            projectId = "pack123",
            name = "1.2.0",
            versionNumber = "1.2.0",
            downloadUrl = "$baseUrl/cdn-official/data/pack/1/test.mrpack",
            fileName = "test.mrpack",
            fileSizeBytes = mrpackBytes.size.toLong(),
            sha1 = mrpackSha1,
        )

        val instance = installer.installModpack(
            modpack = summary,
            version = version,
            serverName = "My Fabric SMP",
            maxRamMb = 2048,
            autoAcceptEula = true,
            useMirror = true,
            runInstallerHook = { _, _, _ -> Result.success(Unit) },
        ).getOrThrow()

        assertEquals(InstallStage.COMPLETED, installer.progress.value.stage)
        assertEquals("My Fabric SMP", instance.name)
        assertEquals(ServerLoader.FABRIC, instance.loader)
        assertEquals("1.21.4", instance.mcVersion)
        assertEquals(21, instance.requiredJavaVersion)
        assertEquals(ServerLaunchMode.JAR, instance.launchMode)
        assertEquals("fabric-server-launch.jar", instance.jarFileName)
        assertEquals(1, instance.installedModCount)

        val serverDir = File(instance.directoryPath)
        assertTrue(File(serverDir, "fabric-server-launch.jar").isFile)
        assertTrue(File(serverDir, "mods/lithium.jar").isFile)
        assertFalse(File(serverDir, "mods/iris-client-only.jar").exists())
        // server-overrides/ must override overrides/
        assertEquals("mode = \"server\"", File(serverDir, "config/pack.toml").readText())
        assertEquals("hello", File(serverDir, "config/shared.txt").readText())
        assertTrue(File(serverDir, "eula.txt").readText().contains("eula=true"))
        assertTrue(File(serverDir, "server.properties").isFile)
    }

    @Test
    fun `installServerCore runs installer hook for NeoForge and auto-detects unix_args_txt`() = runTest {
        val fakeInstallerBytes = "fake-neoforge-installer".toByteArray(StandardCharsets.UTF_8)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/bmcl/maven/net/neoforged/neoforge/21.1.120/neoforge-21.1.120-installer.jar" ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(fakeInstallerBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val core = ServerCoreOption(
            loader = ServerLoader.NEOFORGE,
            mcVersion = "1.21.1",
            buildId = "21.1.120",
            displayName = "NeoForge 1.21.1 (21.1.120)",
            downloadUrl = "$baseUrl/neoforge-maven/releases/net/neoforged/neoforge/21.1.120/neoforge-21.1.120-installer.jar",
            fileName = "neoforge-21.1.120-installer.jar",
            requiredJavaVersion = 21,
            isInstaller = true,
        )

        var hookCalledWithJre: JreVersion? = null
        val instance = installer.installServerCore(
            core = core,
            serverName = "NeoForge Test",
            maxRamMb = 2048,
            autoAcceptEula = true,
            useMirror = true,
            runInstallerHook = { installerJar, workDir, jreVersion ->
                assertTrue(installerJar.isFile)
                hookCalledWithJre = jreVersion
                val argsFile = File(workDir, "libraries/net/neoforged/neoforge/21.1.120/unix_args.txt")
                argsFile.parentFile?.mkdirs()
                argsFile.writeText("-p libraries/net/neoforged/bootstrap.jar")
                Result.success(Unit)
            },
        ).getOrThrow()

        assertEquals(JreVersion.JAVA_21, hookCalledWithJre)
        assertEquals(ServerLoader.NEOFORGE, instance.loader)
        assertEquals(ServerLaunchMode.ARGS_FILE, instance.launchMode)
        assertEquals("libraries/net/neoforged/neoforge/21.1.120/unix_args.txt", instance.argsFilePath)
    }

    @Test
    fun `importLocalPackage unwraps single-root zip server pack and detects Forge unix_args_txt`() = runTest {
        val zipBytes = buildZipBytes(
            mapOf(
                "MyForgePack-1.20.1/libraries/net/minecraftforge/forge/1.20.1-47.3.0/unix_args.txt" to
                    "-Dforge.enabled=true".toByteArray(StandardCharsets.UTF_8),
                "MyForgePack-1.20.1/mods/create.jar" to "create-bytes".toByteArray(StandardCharsets.UTF_8),
                "MyForgePack-1.20.1/mods/jei.jar" to "jei-bytes".toByteArray(StandardCharsets.UTF_8),
            ),
        )

        val instance = installer.importLocalPackage(
            inputStream = ByteArrayInputStream(zipBytes),
            fileName = "MyForgePack-1.20.1.zip",
            serverName = "Local Forge Pack",
            mcVersionHint = "1.20.1",
            maxRamMb = 1536,
            autoAcceptEula = true,
            useMirror = false,
            runInstallerHook = { _, _, _ -> Result.success(Unit) },
        ).getOrThrow()

        assertEquals(ServerLoader.FORGE, instance.loader)
        assertEquals("1.20.1", instance.mcVersion)
        assertEquals(17, instance.requiredJavaVersion)
        assertEquals(ServerLaunchMode.ARGS_FILE, instance.launchMode)
        assertEquals("libraries/net/minecraftforge/forge/1.20.1-47.3.0/unix_args.txt", instance.argsFilePath)
        assertEquals(2, instance.installedModCount)
        assertTrue(File(instance.directoryPath, "mods/create.jar").isFile)
    }

    @Test
    fun `importLocalPackage handles standalone jar and blocks zip-slip archives`() = runTest {
        val jarBytes = "fake-purpur-server-jar".toByteArray(StandardCharsets.UTF_8)
        val jarInstance = installer.importLocalPackage(
            inputStream = ByteArrayInputStream(jarBytes),
            fileName = "purpur-1.20.4-2176.jar",
            serverName = "Purpur Local",
            mcVersionHint = "1.21.1",
            maxRamMb = 1024,
            autoAcceptEula = true,
            useMirror = false,
            runInstallerHook = { _, _, _ -> Result.success(Unit) },
        ).getOrThrow()

        assertEquals(ServerLoader.PURPUR, jarInstance.loader)
        assertEquals("1.20.4", jarInstance.mcVersion)
        assertEquals(17, jarInstance.requiredJavaVersion)
        assertEquals(ServerLaunchMode.JAR, jarInstance.launchMode)
        assertEquals("purpur-1.20.4-2176.jar", jarInstance.jarFileName)
        assertNotNull(File(jarInstance.directoryPath, "purpur-1.20.4-2176.jar").takeIf { it.isFile })

        // Zip-slip archive must fail cleanly and leave no orphaned partial serverDir
        val existingDirsBeforeFail = serversRoot.listFiles()?.map { it.name }.orEmpty().toSet()
        val maliciousZip = buildZipBytes(
            mapOf("../escaped.txt" to "pwned".toByteArray(StandardCharsets.UTF_8)),
        )
        val failedResult = installer.importLocalPackage(
            inputStream = ByteArrayInputStream(maliciousZip),
            fileName = "evil.zip",
            serverName = "Evil",
            runInstallerHook = { _, _, _ -> Result.success(Unit) },
        )
        assertTrue(failedResult.isFailure)
        assertEquals(InstallStage.FAILED, installer.progress.value.stage)
        val dirsAfterFail = serversRoot.listFiles()?.map { it.name }.orEmpty().toSet()
        assertEquals(existingDirsBeforeFail, dirsAfterFail)
    }

    @Test
    fun `importLocalPackage handles local mrpack archive using full modpack installation pipeline`() = runTest {
        val modBytes = "fake-sodium-extra-server-mod".toByteArray(StandardCharsets.UTF_8)
        val modSha1 = sha1Hex(modBytes)
        val fabricJarBytes = "fake-fabric-launcher".toByteArray(StandardCharsets.UTF_8)

        val indexJson = """
            {
              "formatVersion": 1,
              "game": "minecraft",
              "versionId": "0.9",
              "name": "Local Imported Pack",
              "dependencies": { "minecraft": "1.20.4", "fabric-loader": "0.15.11" },
              "files": [
                {
                  "path": "mods/ferritecore.jar",
                  "hashes": { "sha1": "$modSha1" },
                  "env": { "client": "optional", "server": "required" },
                  "downloads": ["$baseUrl/cdn-official/data/fc/1/ferritecore.jar"],
                  "fileSize": ${modBytes.size}
                }
              ]
            }
        """.trimIndent()

        val localMrpack = buildZipBytes(
            mapOf(
                "modrinth.index.json" to indexJson.toByteArray(StandardCharsets.UTF_8),
                "server-overrides/config/server.cfg" to "enabled=true".toByteArray(StandardCharsets.UTF_8),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/cdn-official/data/fc/1/ferritecore.jar" -> MockResponse().setResponseCode(200).setBody(Buffer().write(modBytes))
                "/fabric/v2/versions/installer" -> MockResponse().setResponseCode(200).setBody("""[{"version":"1.0.1","stable":true}]""")
                "/fabric/v2/versions/loader/1.20.4/0.15.11/1.0.1/server/jar" -> MockResponse().setResponseCode(200).setBody(Buffer().write(fabricJarBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val instance = installer.importLocalPackage(
            inputStream = ByteArrayInputStream(localMrpack),
            fileName = "local-pack.mrpack",
            serverName = "Local Mrpack Server",
            mcVersionHint = "1.21.1",
            maxRamMb = 1536,
            autoAcceptEula = true,
            useMirror = false,
            runInstallerHook = { _, _, _ -> Result.success(Unit) },
        ).getOrThrow()

        assertEquals(ServerLoader.FABRIC, instance.loader)
        assertEquals("1.20.4", instance.mcVersion)
        assertEquals(17, instance.requiredJavaVersion)
        assertEquals(1, instance.installedModCount)
        assertEquals("enabled=true", File(instance.directoryPath, "config/server.cfg").readText())
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha1Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
