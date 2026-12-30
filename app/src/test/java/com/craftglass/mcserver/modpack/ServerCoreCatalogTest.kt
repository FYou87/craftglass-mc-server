package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ServerLoader
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerCoreCatalogTest {

    private lateinit var server: MockWebServer
    private lateinit var catalog: ServerCoreCatalog
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        baseUrl = server.url("").toString().trimEnd('/')
        val endpoints = MirrorEndpointResolver(
            paperApiBase = "$baseUrl/paper/v3",
            purpurApiBase = "$baseUrl/purpur/v2",
            fabricMetaBase = "$baseUrl/fabric/v2",
            mojangMetaBase = "$baseUrl/mojang",
            bmclapiBase = "$baseUrl/bmcl",
            forgePromotionsBase = "$baseUrl/forge-promo",
            forgeMavenBase = "$baseUrl/forge-maven",
            neoForgeMavenBase = "$baseUrl/neoforge-maven",
            quiltMetaBase = "$baseUrl/quilt/v3",
        )
        catalog = ServerCoreCatalog(endpoints = endpoints)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `fetchPaperVersions parses Fill v3 grouped versions and stable builds with Java 17 vs 21`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/paper/v3/projects/paper" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "project": { "id": "paper", "name": "Paper" },
                          "versions": {
                            "26.4": ["26.4.1", "26.4-rc-1"],
                            "1.21": ["1.21.4"],
                            "1.20": ["1.20.4"]
                          }
                        }
                        """.trimIndent(),
                    )
                    "/paper/v3/projects/paper/versions/26.4.1/builds" -> MockResponse().setResponseCode(200).setBody(
                        """
                        [
                          {
                            "id": 15,
                            "channel": "STABLE",
                            "downloads": {
                              "server:default": {
                                "name": "paper-26.4.1-15.jar",
                                "url": "$baseUrl/dl/paper-26.4.1-15.jar"
                              }
                            }
                          }
                        ]
                        """.trimIndent(),
                    )
                    "/paper/v3/projects/paper/versions/1.21.4/builds" -> MockResponse().setResponseCode(200).setBody(
                        """
                        [
                          {
                            "id": 233,
                            "channel": "ALPHA",
                            "downloads": {
                              "server:default": {
                                "name": "paper-1.21.4-233.jar",
                                "url": "$baseUrl/dl/paper-1.21.4-233.jar"
                              }
                            }
                          },
                          {
                            "id": 232,
                            "channel": "STABLE",
                            "downloads": {
                              "server:default": {
                                "name": "paper-1.21.4-232.jar",
                                "url": "$baseUrl/dl/paper-1.21.4-232.jar"
                              }
                            }
                          }
                        ]
                        """.trimIndent(),
                    )
                    "/paper/v3/projects/paper/versions/1.20.4/builds" -> MockResponse().setResponseCode(200).setBody(
                        """
                        [
                          {
                            "id": 499,
                            "channel": "STABLE",
                            "downloads": {
                              "server:default": {
                                "name": "paper-1.20.4-499.jar",
                                "url": "$baseUrl/dl/paper-1.20.4-499.jar"
                              }
                            }
                          }
                        ]
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchPaperVersions(useMirror = true, maxVersions = 10).getOrThrow()
        assertEquals(3, options.size)

        // Newest first, RC excluded, STABLE build preferred over ALPHA
        assertEquals("26.4.1", options[0].mcVersion)
        assertEquals(21, options[0].requiredJavaVersion)
        assertEquals("15", options[0].buildId)

        assertEquals("1.21.4", options[1].mcVersion)
        assertEquals("232", options[1].buildId)
        assertEquals(21, options[1].requiredJavaVersion)
        assertEquals("$baseUrl/dl/paper-1.21.4-232.jar", options[1].downloadUrl)
        assertFalse(options[1].isInstaller)

        assertEquals("1.20.4", options[2].mcVersion)
        assertEquals(17, options[2].requiredJavaVersion)
    }

    @Test
    fun `fetchPurpurVersions parses versions and resolves latest builds`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/purpur/v2/purpur" -> MockResponse().setResponseCode(200).setBody(
                        """{"project":"purpur","versions":["1.20.1","1.21.4","1.21.4-rc1"]}""",
                    )
                    "/purpur/v2/purpur/1.21.4" -> MockResponse().setResponseCode(200).setBody(
                        """{"project":"purpur","version":"1.21.4","builds":{"latest":"2416","all":["2415","2416"]}}""",
                    )
                    "/purpur/v2/purpur/1.20.1" -> MockResponse().setResponseCode(200).setBody(
                        """{"project":"purpur","version":"1.20.1","builds":{"latest":"2062","all":["2062"]}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchPurpurVersions(useMirror = false, maxVersions = 5).getOrThrow()
        assertEquals(2, options.size)
        assertEquals("1.21.4", options[0].mcVersion)
        assertEquals("2416", options[0].buildId)
        assertEquals("$baseUrl/purpur/v2/purpur/1.21.4/2416/download", options[0].downloadUrl)
        assertEquals(21, options[0].requiredJavaVersion)
        assertEquals("1.20.1", options[1].mcVersion)
        assertEquals(17, options[1].requiredJavaVersion)
    }

    @Test
    fun `fetchFabricVersions builds direct runnable server jar URLs`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/bmcl/fabric-meta/v2/versions/game" -> MockResponse().setResponseCode(200).setBody(
                        """[{"version":"1.21.4","stable":true},{"version":"24w45a","stable":false},{"version":"1.20.1","stable":true}]""",
                    )
                    "/bmcl/fabric-meta/v2/versions/loader" -> MockResponse().setResponseCode(200).setBody(
                        """[{"version":"0.16.10","stable":true},{"version":"0.16.9","stable":true}]""",
                    )
                    "/bmcl/fabric-meta/v2/versions/installer" -> MockResponse().setResponseCode(200).setBody(
                        """[{"version":"1.0.1","stable":true}]""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchFabricVersions(useMirror = true, maxVersions = 10).getOrThrow()
        assertEquals(2, options.size)
        assertEquals(ServerLoader.FABRIC, options[0].loader)
        assertEquals("1.21.4", options[0].mcVersion)
        assertEquals("$baseUrl/fabric/v2/versions/loader/1.21.4/0.16.10/1.0.1/server/jar", options[0].downloadUrl)
        assertFalse(options[0].isInstaller)
        assertEquals(21, options[0].requiredJavaVersion)
        assertEquals(17, options[1].requiredJavaVersion)
    }

    @Test
    fun `fetchVanillaVersions falls back from BMCLAPI to Mojang manifest and parses server jar URL`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/bmcl/mc/game/version_manifest_v2.json" -> MockResponse().setResponseCode(503)
                    "/mojang/mc/game/version_manifest_v2.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "versions": [
                            { "id": "1.21.4", "type": "release", "url": "$baseUrl/mojang/v1/1.21.4.json" },
                            { "id": "24w40a", "type": "snapshot", "url": "$baseUrl/mojang/v1/24w40a.json" },
                            { "id": "1.20.4", "type": "release", "url": "$baseUrl/mojang/v1/1.20.4.json" }
                          ]
                        }
                        """.trimIndent(),
                    )
                    "/mojang/v1/1.21.4.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "javaVersion": { "majorVersion": 21 },
                          "downloads": { "server": { "url": "https://piston-data.mojang.com/v1/objects/abc/server.jar" } }
                        }
                        """.trimIndent(),
                    )
                    "/mojang/v1/1.20.4.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "javaVersion": { "majorVersion": 17 },
                          "downloads": { "server": { "url": "https://piston-data.mojang.com/v1/objects/def/server.jar" } }
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchVanillaVersions(useMirror = true, maxVersions = 10).getOrThrow()
        assertEquals(2, options.size)
        assertEquals("1.21.4", options[0].mcVersion)
        assertEquals(21, options[0].requiredJavaVersion)
        assertEquals("https://piston-data.mojang.com/v1/objects/abc/server.jar", options[0].downloadUrl)
        assertEquals("1.20.4", options[1].mcVersion)
        assertEquals(17, options[1].requiredJavaVersion)
    }

    @Test
    fun `fetchForgeVersions parses promotions preferring recommended and marks as installer`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/forge-promo/net/minecraftforge/forge/promotions_slim.json" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "promos": {
                            "1.21.4-latest": "54.1.0",
                            "1.20.1-recommended": "47.3.0",
                            "1.20.1-latest": "47.3.12",
                            "1.12.2-recommended": "14.23.5.2859"
                          }
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchForgeVersions(useMirror = true, maxVersions = 10).getOrThrow()
        assertEquals(2, options.size) // 1.12.2 excluded as < 1.16
        assertEquals("1.21.4", options[0].mcVersion)
        assertEquals("54.1.0", options[0].buildId)
        assertTrue(options[0].isInstaller)
        assertEquals(21, options[0].requiredJavaVersion)

        assertEquals("1.20.1", options[1].mcVersion)
        assertEquals("47.3.0", options[1].buildId) // recommended preferred over latest
        assertEquals(17, options[1].requiredJavaVersion)
    }

    @Test
    fun `parseForgePromotions preserves classic LTS 1_20_1 and 1_19_2 when newer versions exceed limit`() {
        val promosJson = """
            {
              "promos": {
                "26.4.1-latest": "62.0.1",
                "26.3-latest": "61.0.1",
                "26.2-latest": "60.0.1",
                "26.1-latest": "59.0.1",
                "1.21.5-recommended": "55.1.18",
                "1.21.4-recommended": "54.1.0",
                "1.21.1-recommended": "52.0.40",
                "1.20.6-recommended": "50.1.0",
                "1.20.4-recommended": "49.1.0",
                "1.20.1-recommended": "47.3.0",
                "1.19.2-recommended": "43.4.0"
              }
            }
        """.trimIndent()

        val options = catalog.parseForgePromotions(promosJson, maxVersions = 6)
        assertEquals(6, options.size)
        val versions = options.map { it.mcVersion }
        assertTrue(versions.contains("26.4.1"))
        assertTrue(versions.contains("1.20.1"))
        assertTrue(versions.contains("1.19.2"))
    }

    @Test
    fun `fetchNeoForgeVersions maps classic and 26_x versions and prefers stable over beta`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/neoforge-maven/api/maven/versions/releases/net/neoforged/neoforge" -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "isSnapshot": false,
                          "versions": [
                            "20.4.230-beta",
                            "20.4.237",
                            "21.1.119",
                            "21.1.120",
                            "21.1.121-beta",
                            "26.4.1.7-beta"
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val options = catalog.fetchNeoForgeVersions(useMirror = false, maxVersions = 10).getOrThrow()
        assertEquals(3, options.size)

        assertEquals("26.4.1", options[0].mcVersion)
        assertEquals("26.4.1.7-beta", options[0].buildId)
        assertEquals(21, options[0].requiredJavaVersion)
        assertTrue(options[0].isInstaller)

        assertEquals("1.21.1", options[1].mcVersion)
        assertEquals("21.1.120", options[1].buildId) // stable preferred over 21.1.121-beta
        assertEquals(21, options[1].requiredJavaVersion)

        assertEquals("1.20.4", options[2].mcVersion)
        assertEquals("20.4.237", options[2].buildId)
        assertEquals(17, options[2].requiredJavaVersion)
    }
}
