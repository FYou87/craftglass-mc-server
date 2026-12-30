package com.craftglass.mcserver.modpack

import com.google.gson.JsonParser
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ForgeInstallerPreparerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        baseUrl = server.url("").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `parseMavenCoordinateToPath handles bracketed Forge MOJMAPS and standard Gradle coordinates`() {
        val preparer = ForgeInstallerPreparer()
        assertEquals(
            "net/minecraft/server/1.19.2-20220805.130853/server-1.19.2-20220805.130853-mappings.txt",
            preparer.parseMavenCoordinateToPath("[net.minecraft:server:1.19.2-20220805.130853:mappings@txt]"),
        )
        assertEquals(
            "de/oceanlabs/mcp/mcp_config/1.19.2-20220805.130853/mcp_config-1.19.2-20220805.130853.zip",
            preparer.parseMavenCoordinateToPath("[de.oceanlabs.mcp:mcp_config:1.19.2-20220805.130853@zip]"),
        )
        assertEquals(
            "org/ow2/asm/asm/9.5/asm-9.5.jar",
            preparer.parseMavenCoordinateToPath("org.ow2.asm:asm:9.5"),
        )
    }

    @Test
    fun `prepareForOfflineInstall pre-downloads server jar, MOJMAPS, and libraries via mirrors and patches installer jar`() = runTest {
        val serverJarBytes = "mojang-1.19.2-server-jar-bytes".toByteArray(StandardCharsets.UTF_8)
        val mappingsBytes = "net.minecraft.server.Main -> a:".toByteArray(StandardCharsets.UTF_8)
        val asmBytes = "fake-asm-9.5-jar".toByteArray(StandardCharsets.UTF_8)
        val installerToolsBytes = "fake-forge-installertools-1.3.0".toByteArray(StandardCharsets.UTF_8)

        val installProfileJson = """
            {
              "spec": 1,
              "minecraft": "1.19.2",
              "version": "1.19.2-forge-43.3.5",
              "mirrorList": "https://files.minecraftforge.net/mirrors-2.0.json",
              "serverJarPath": "{LIBRARY_DIR}/net/minecraft/server/{MINECRAFT_VERSION}/server-{MINECRAFT_VERSION}.jar",
              "data": {
                "MOJMAPS": {
                  "client": "[net.minecraft:client:1.19.2-20220805.130853:mappings@txt]",
                  "server": "[net.minecraft:server:1.19.2-20220805.130853:mappings@txt]"
                }
              },
              "processors": [
                {
                  "jar": "net.minecraftforge:installertools:1.3.0",
                  "args": ["--task", "DOWNLOAD_MOJMAPS", "--version", "1.19.2", "--side", "{SIDE}", "--output", "{MOJMAPS}"]
                },
                {
                  "jar": "net.minecraftforge:jarsplitter:1.1.4",
                  "args": ["--input", "{MC_UNPACKED}", "--slim", "{MC_SLIM}", "--extra", "{MC_EXTRA}"],
                  "outputs": {
                    "{MC_SLIM}": "{MC_SLIM_SHA}",
                    "{MC_EXTRA}": "{MC_EXTRA_SHA}"
                  }
                }
              ],
              "libraries": [
                {
                  "name": "net.minecraftforge:installertools:1.3.0",
                  "downloads": {
                    "artifact": {
                      "path": "net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
                      "url": "$baseUrl/forge-official/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
                      "sha1": "${sha1Hex(installerToolsBytes)}",
                      "size": ${installerToolsBytes.size}
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val versionJson = """
            {
              "id": "1.19.2-forge-43.3.5",
              "libraries": [
                {
                  "name": "org.ow2.asm:asm:9.5",
                  "downloads": {
                    "artifact": {
                      "path": "org/ow2/asm/asm/9.5/asm-9.5.jar",
                      "url": "$baseUrl/forge-official/org/ow2/asm/asm/9.5/asm-9.5.jar",
                      "sha1": "${sha1Hex(asmBytes)}",
                      "size": ${asmBytes.size}
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val sourceJar = File(tempFolder.root, "forge-1.19.2-43.3.5-installer.jar")
        writeZip(
            sourceJar,
            mapOf(
                "install_profile.json" to installProfileJson.toByteArray(StandardCharsets.UTF_8),
                "version.json" to versionJson.toByteArray(StandardCharsets.UTF_8),
                "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n".toByteArray(StandardCharsets.UTF_8),
                "META-INF/FORGE.SF" to "dummy-signature".toByteArray(StandardCharsets.UTF_8),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/bmcl/mc/game/version_manifest_v2.json" -> MockResponse().setResponseCode(200).setBody(
                        """{"versions":[{"id":"1.19.2","type":"release","url":"$baseUrl/bmcl/v1/1.19.2.json"}]}""",
                    )
                    "/bmcl/v1/1.19.2.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "downloads": {
                            "server": {
                              "url": "$baseUrl/bmcl/v1/objects/server.jar",
                              "sha1": "${sha1Hex(serverJarBytes)}",
                              "size": ${serverJarBytes.size}
                            },
                            "server_mappings": {
                              "url": "$baseUrl/bmcl/v1/objects/server.txt",
                              "sha1": "${sha1Hex(mappingsBytes)}",
                              "size": ${mappingsBytes.size}
                            }
                          }
                        }
                        """.trimIndent(),
                    )
                    "/bmcl/v1/objects/server.jar" -> MockResponse().setResponseCode(200).setBody(Buffer().write(serverJarBytes))
                    "/bmcl/v1/objects/server.txt" -> MockResponse().setResponseCode(200).setBody(Buffer().write(mappingsBytes))
                    // Standard Maven lib fetched from Aliyun mirror
                    "/aliyun/org/ow2/asm/asm/9.5/asm-9.5.jar" ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(asmBytes))
                    // Direct OpenBMCLAPI fails 503, BMCLAPI returns 429, CreeperHost succeeds!
                    "/qlu/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar" ->
                        MockResponse().setResponseCode(503)
                    "/bmcl/maven/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar" ->
                        MockResponse().setResponseCode(429)
                    "/creeperhost/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar" ->
                        MockResponse().setResponseCode(200).setBody(Buffer().write(installerToolsBytes))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val endpoints = MirrorEndpointResolver(
            mojangMetaBase = "$baseUrl/mojang",
            bmclapiBase = "$baseUrl/bmcl",
            forgeMavenBase = "$baseUrl/forge-official",
            directBmclMavenBase = "$baseUrl/qlu",
            aliyunMavenBase = "$baseUrl/aliyun",
            creeperHostMavenBase = "$baseUrl/creeperhost",
        )
        val preparer = ForgeInstallerPreparer(endpoints = endpoints)
        val serverDir = tempFolder.newFolder("srv")
        val tempDir = tempFolder.newFolder("tmp")

        val prepared = preparer.prepareForOfflineInstall(
            installerJar = sourceJar,
            serverDir = serverDir,
            tempDir = tempDir,
            useMirror = true,
        )

        assertTrue(prepared.offlineReady)
        assertEquals(2, prepared.preDownloadedLibraries)
        assertTrue(File(serverDir, "libraries/net/minecraft/server/1.19.2/server-1.19.2.jar").isFile)
        assertTrue(
            File(serverDir, "libraries/net/minecraft/server/1.19.2-20220805.130853/server-1.19.2-20220805.130853-mappings.txt")
                .isFile,
        )
        assertTrue(File(serverDir, "libraries/org/ow2/asm/asm/9.5/asm-9.5.jar").isFile)
        assertTrue(
            File(serverDir, "libraries/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar").isFile,
        )

        // Inspect patched installer JAR: mirrorList cleared, DOWNLOAD_MOJMAPS removed, signature stripped
        ZipFile(prepared.installerJar).use { z ->
            assertEquals(null, z.getEntry("META-INF/FORGE.SF"))
            val patchedProfile = JsonParser.parseString(
                z.getInputStream(z.getEntry("install_profile.json")).bufferedReader().readText(),
            ).asJsonObject
            assertFalse(patchedProfile.has("mirrorList"))
            val procs = patchedProfile.getAsJsonArray("processors")
            assertEquals(1, procs.size())
            assertFalse(procs.toString().contains("DOWNLOAD_MOJMAPS"))
            assertTrue(procs.toString().contains("jarsplitter"))
            assertFalse(procs[0].asJsonObject.has("outputs"))
        }
    }

    @Test
    fun `prepareForOfflineInstall keeps DOWNLOAD_MOJMAPS intact and skips raw mappings for Forge 1_21_5 sanitize tsrg`() = runTest {
        val serverJarBytes = "mojang-1.21.5-server-jar".toByteArray(StandardCharsets.UTF_8)
        val rawProguardBytes = "raw-unsanitized-proguard-mappings".toByteArray(StandardCharsets.UTF_8)
        val libBytes = "fake-installertools-1.4.3".toByteArray(StandardCharsets.UTF_8)

        val installProfileJson = """
            {
              "spec": 1,
              "minecraft": "1.21.5",
              "version": "1.21.5-forge-55.1.18",
              "mirrorList": "https://files.minecraftforge.net/mirrors-2.0.json",
              "serverJarPath": "{LIBRARY_DIR}/net/minecraft/server/{MINECRAFT_VERSION}/server-{MINECRAFT_VERSION}.jar",
              "data": {
                "MOJMAPS": {
                  "server": "[net.minecraft:server:1.21.5:mappings@tsrg]"
                }
              },
              "processors": [
                {
                  "jar": "net.minecraftforge:installertools:1.4.3",
                  "args": ["--task", "DOWNLOAD_MOJMAPS", "--sanitize", "--version", "1.21.5", "--side", "{SIDE}", "--output", "{MOJMAPS}"]
                },
                {
                  "jar": "net.minecraftforge:ForgeAutoRenamingTool:1.0.6:all",
                  "args": ["--input", "{MC_UNPACKED}", "--output", "{MC_OFF}", "--names", "{MOJMAPS}"],
                  "outputs": {
                    "{MC_OFF}": "{MC_OFF_SHA}"
                  }
                },
                {
                  "jar": "net.minecraftforge:binarypatcher:1.1.1",
                  "args": ["--clean", "{MC_OFF}", "--output", "{PATCHED}", "--apply", "{BINPATCH}"],
                  "outputs": {
                    "{PATCHED}": "{PATCHED_SHA}"
                  }
                }
              ],
              "libraries": [
                {
                  "name": "net.minecraftforge:installertools:1.4.3",
                  "downloads": {
                    "artifact": {
                      "path": "net/minecraftforge/installertools/1.4.3/installertools-1.4.3.jar",
                      "url": "$baseUrl/forge-official/net/minecraftforge/installertools/1.4.3/installertools-1.4.3.jar",
                      "sha1": "${sha1Hex(libBytes)}",
                      "size": ${libBytes.size}
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val sourceJar = File(tempFolder.root, "forge-1.21.5-55.1.18-installer.jar")
        writeZip(
            sourceJar,
            mapOf(
                "install_profile.json" to installProfileJson.toByteArray(StandardCharsets.UTF_8),
                "version.json" to """{"id":"1.21.5-forge-55.1.18","libraries":[]}""".toByteArray(StandardCharsets.UTF_8),
            ),
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/bmcl/mc/game/version_manifest_v2.json" -> MockResponse().setResponseCode(200).setBody(
                    """{"versions":[{"id":"1.21.5","type":"release","url":"$baseUrl/bmcl/v1/1.21.5.json"}]}""",
                )
                "/bmcl/v1/1.21.5.json" -> MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "downloads": {
                        "server": { "url": "$baseUrl/bmcl/v1/objects/server.jar", "sha1": "${sha1Hex(serverJarBytes)}", "size": ${serverJarBytes.size} },
                        "server_mappings": { "url": "$baseUrl/bmcl/v1/objects/server.txt", "sha1": "${sha1Hex(rawProguardBytes)}", "size": ${rawProguardBytes.size} }
                      }
                    }
                    """.trimIndent(),
                )
                "/bmcl/v1/objects/server.jar" -> MockResponse().setResponseCode(200).setBody(Buffer().write(serverJarBytes))
                "/bmcl/v1/objects/server.txt" -> MockResponse().setResponseCode(200).setBody(Buffer().write(rawProguardBytes))
                "/qlu/net/minecraftforge/installertools/1.4.3/installertools-1.4.3.jar" ->
                    MockResponse().setResponseCode(200).setBody(Buffer().write(libBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }

        val endpoints = MirrorEndpointResolver(
            mojangMetaBase = "$baseUrl/mojang",
            bmclapiBase = "$baseUrl/bmcl",
            forgeMavenBase = "$baseUrl/forge-official",
            directBmclMavenBase = "$baseUrl/qlu",
            aliyunMavenBase = "$baseUrl/aliyun",
            creeperHostMavenBase = "$baseUrl/creeperhost",
        )
        val preparer = ForgeInstallerPreparer(endpoints = endpoints)
        val serverDir = tempFolder.newFolder("srv-1215")
        val tempDir = tempFolder.newFolder("tmp-1215")

        val prepared = preparer.prepareForOfflineInstall(
            installerJar = sourceJar,
            serverDir = serverDir,
            tempDir = tempDir,
            useMirror = true,
        )

        // server.jar and library were pre-downloaded, but raw Proguard txt must NOT be written to .tsrg
        assertEquals(1, prepared.preDownloadedLibraries)
        assertTrue(File(serverDir, "libraries/net/minecraft/server/1.21.5/server-1.21.5.jar").isFile)
        assertTrue(File(serverDir, "libraries/net/minecraftforge/installertools/1.4.3/installertools-1.4.3.jar").isFile)
        assertFalse(File(serverDir, "libraries/net/minecraft/server/1.21.5/server-1.21.5-mappings.tsrg").exists())

        // Patched installer keeps DOWNLOAD_MOJMAPS --sanitize intact and removes mirrorList
        ZipFile(prepared.installerJar).use { z ->
            val patchedProfile = JsonParser.parseString(
                z.getInputStream(z.getEntry("install_profile.json")).bufferedReader().readText(),
            ).asJsonObject
            assertFalse(patchedProfile.has("mirrorList"))
            val procs = patchedProfile.getAsJsonArray("processors")
            assertEquals(3, procs.size())
            assertTrue(procs.toString().contains("DOWNLOAD_MOJMAPS"))
            assertTrue(procs.toString().contains("--sanitize"))
            for (el in procs) {
                assertFalse(el.asJsonObject.has("outputs"))
            }
        }
    }

    @Test
    fun `HttpHelper resumes partial download with Range 206 and verifies complete SHA-1`() = runTest {
        val fullPayload = ("CraftGlass-Modpack-Chunk-One-" + "CraftGlass-Modpack-Chunk-Two-1234567890")
            .toByteArray(StandardCharsets.UTF_8)
        val fullSha1 = sha1Hex(fullPayload)
        val splitPoint = 29

        val dest = File(tempFolder.root, "resumed.mrpack")
        // Seed a partial file as if an earlier attempt dropped mid-stream
        val partFile = File(tempFolder.root, "resumed.mrpack.part")
        partFile.writeBytes(fullPayload.copyOfRange(0, splitPoint))

        var seenRangeHeader: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRangeHeader = request.getHeader("Range")
                val remainder = fullPayload.copyOfRange(splitPoint, fullPayload.size)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $splitPoint-${fullPayload.size - 1}/${fullPayload.size}")
                    .setBody(Buffer().write(remainder))
            }
        }

        val client = OkHttpClient()
        HttpHelper.downloadFileWithFallback(
            httpClient = client,
            urls = listOf(server.url("/pack.mrpack").toString()),
            destination = dest,
            expectedSha1 = fullSha1,
            maxRetries = 2,
        )

        assertEquals("bytes=$splitPoint-", seenRangeHeader)
        assertTrue(dest.isFile)
        assertEquals(fullPayload.size.toLong(), dest.length())
        assertEquals(fullSha1, HttpHelper.computeHash(dest, "SHA-1"))
        assertFalse(partFile.exists())
    }

    @Test
    fun `SafeRedirectLocationInterceptor encodes raw spaces and brackets from MCIM 302 Location headers`() = runTest {
        val payload = "zombie-invade-100-days-mrpack-content".toByteArray(StandardCharsets.UTF_8)
        val payloadSha1 = sha1Hex(payload)
        var capturedRedirectPath: String? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/mcim/Zombie%20Invade%20100%20Days%202.3%20%5Bserver%5D.mrpack" -> {
                        // Simulate MCIM returning unencoded raw spaces & brackets in Location header!
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader(
                                "Location",
                                "$baseUrl/cdn/Zombie Invade 100 Days 2.3 [server].mrpack",
                            )
                    }
                    "/cdn/Zombie%20Invade%20100%20Days%202.3%20%5Bserver%5D.mrpack" -> {
                        capturedRedirectPath = request.path
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(Buffer().write(payload))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val client = HttpHelper.defaultHttpClient()
        val dest = File(tempFolder.root, "zombie.mrpack")
        HttpHelper.downloadFileWithFallback(
            httpClient = client,
            urls = listOf("$baseUrl/mcim/Zombie%20Invade%20100%20Days%202.3%20%5Bserver%5D.mrpack"),
            destination = dest,
            expectedSha1 = payloadSha1,
            maxRetries = 1,
        )

        assertEquals("/cdn/Zombie%20Invade%20100%20Days%202.3%20%5Bserver%5D.mrpack", capturedRedirectPath)
        assertTrue(dest.isFile)
        assertEquals(payloadSha1, HttpHelper.computeHash(dest, "SHA-1"))
    }

    @Test
    fun `ResilientDns sorts IPv4 ahead of IPv6 and falls back to DoH JSON when system DNS fails`() {
        val ipv6 = InetAddress.getByName("2001:db8::1")
        val ipv4 = InetAddress.getByName("104.21.58.163")
        val mixedDns = ResilientDns(
            systemDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(ipv6, ipv4)
            },
            dohEndpoints = emptyList(),
        )
        val sorted = mixedDns.lookup("example.com")
        assertTrue(sorted.first() is Inet4Address)
        assertEquals("104.21.58.163", sorted.first().hostAddress)

        // When system DNS throws UnknownHostException, DoH JSON endpoint resolves IPv4 cleanly
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"Status":0,"Answer":[{"name":"maven.minecraftforge.net.","type":1,"TTL":60,"data":"104.21.58.163"}]}""",
            ),
        )
        val failingSystemDns = ResilientDns(
            systemDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    throw UnknownHostException("Unable to resolve host \"$hostname\"")
                }
            },
            dohEndpoints = listOf(server.url("/resolve").toString()),
        )
        val resolved = failingSystemDns.lookup("maven.minecraftforge.net")
        assertEquals(1, resolved.size)
        assertEquals("104.21.58.163", resolved.first().hostAddress)
    }

    @Test
    fun `HttpHelper reports aggregated errors from all failed mirror and upstream hosts`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(404))
        val client = OkHttpClient()
        val dest = File(tempFolder.root, "out.jar")
        try {
            HttpHelper.downloadFileWithFallback(
                httpClient = client,
                urls = listOf(
                    server.url("/mirror/a.jar").toString(),
                    server.url("/official/a.jar").toString(),
                ),
                destination = dest,
                maxRetries = 1,
            )
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("HTTP 503"))
            assertTrue(e.message.orEmpty().contains("HTTP 404"))
        }
    }

    private fun writeZip(dest: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(FileOutputStream(dest)).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
}
