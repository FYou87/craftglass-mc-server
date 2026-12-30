package com.craftglass.mcserver.modpack

import com.craftglass.mcserver.model.ModpackSearchQuery
import com.craftglass.mcserver.model.ModpackSortBy
import com.craftglass.mcserver.model.ServerLoader
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ModrinthClientTest {

    private lateinit var mirrorServer: MockWebServer
    private lateinit var officialServer: MockWebServer
    private lateinit var client: ModrinthClient

    @Before
    fun setUp() {
        mirrorServer = MockWebServer().apply { start() }
        officialServer = MockWebServer().apply { start() }
        val endpoints = MirrorEndpointResolver(
            modrinthApiBase = officialServer.url("/v2").toString().trimEnd('/'),
            mcimModrinthApiBase = mirrorServer.url("/modrinth/v2").toString().trimEnd('/'),
        )
        client = ModrinthClient(endpoints = endpoints)
    }

    @After
    fun tearDown() {
        mirrorServer.shutdown()
        officialServer.shutdown()
    }

    @Test
    fun `searchModpacks sends server-compatible facets and parses loaders and categories`() = runTest {
        mirrorServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "hits": [
                    {
                      "project_id": "abc123",
                      "slug": "better-fabric",
                      "title": "Better Fabric SMP",
                      "description": "Multiplayer survival modpack",
                      "author": "DevTeam",
                      "icon_url": "https://cdn.modrinth.com/data/abc123/icon.png",
                      "downloads": 250000,
                      "follows": 4200,
                      "categories": ["adventure", "fabric", "multiplayer"],
                      "display_categories": ["adventure", "multiplayer"],
                      "versions": ["1.20.4", "1.21.1"],
                      "server_side": "required",
                      "date_modified": "2026-01-15T10:00:00Z"
                    }
                  ],
                  "offset": 0,
                  "limit": 10,
                  "total_hits": 1
                }
                """.trimIndent(),
            ),
        )

        val result = client.searchModpacks(
            ModpackSearchQuery(
                query = "survival",
                mcVersion = "1.21.1",
                loader = ServerLoader.FABRIC,
                category = "adventure",
                sortBy = ModpackSortBy.DOWNLOADS,
                offset = 0,
                limit = 10,
            ),
            useMirror = true,
        ).getOrThrow()

        val recorded = mirrorServer.takeRequest()
        val requestPath = recorded.path.orEmpty()
        assertTrue(requestPath.startsWith("/modrinth/v2/search?"))
        assertTrue(requestPath.contains("query=survival"))
        assertTrue(requestPath.contains("index=downloads"))
        assertTrue(requestPath.contains("project_type%3Amodpack") || requestPath.contains("project_type:modpack"))
        assertTrue(requestPath.contains("server_side%3Arequired") || requestPath.contains("server_side:required"))
        assertTrue(requestPath.contains("versions%3A1.21.1") || requestPath.contains("versions:1.21.1"))
        assertTrue(requestPath.contains("categories%3Afabric") || requestPath.contains("categories:fabric"))

        assertEquals(1, result.totalHits)
        val pack = result.hits.single()
        assertEquals("abc123", pack.id)
        assertEquals("Better Fabric SMP", pack.title)
        assertEquals(listOf("fabric"), pack.loaders)
        assertEquals(listOf("adventure", "multiplayer"), pack.categories)
        assertEquals(250000L, pack.downloads)
    }

    @Test
    fun `searchModpacks automatically falls back to official Modrinth when MCIM mirror fails`() = runTest {
        mirrorServer.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        officialServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "hits": [
                    {
                      "project_id": "fallback1",
                      "slug": "skyblock-tech",
                      "title": "Skyblock Tech",
                      "description": "Automation pack",
                      "author": "CraftAuthor",
                      "downloads": 99000,
                      "follows": 1200,
                      "categories": ["technology", "neoforge"],
                      "versions": ["1.21.1"],
                      "server_side": "optional",
                      "date_modified": "2026-02-01T00:00:00Z"
                    }
                  ],
                  "offset": 0,
                  "limit": 20,
                  "total_hits": 1
                }
                """.trimIndent(),
            ),
        )

        val result = client.getCuratedRecommendedModpacks(
            preset = CuratedModpackPreset.TECHNOLOGY,
            useMirror = true,
        ).getOrThrow()

        assertEquals(1, mirrorServer.requestCount)
        assertEquals(1, officialServer.requestCount)
        assertEquals("fallback1", result.hits.single().id)
        assertEquals(listOf("neoforge"), result.hits.single().loaders)
    }

    @Test
    fun `getModpackVersions selects primary mrpack file and sorts newest first even if mirror returns oldest first`() = runTest {
        mirrorServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200).setBody(
                    """
                    [
                      {
                        "id": "verOld",
                        "project_id": "proj1",
                        "name": "v1.0.0",
                        "version_number": "1.0.0",
                        "changelog": "Initial release",
                        "game_versions": ["1.20.1"],
                        "loaders": ["forge"],
                        "date_published": "2024-05-01T00:00:00Z",
                        "featured": false,
                        "files": [
                          {
                            "url": "https://cdn.modrinth.com/data/proj1/versions/verOld/pack-1.0.mrpack",
                            "filename": "pack-1.0.mrpack",
                            "primary": true,
                            "size": 10240,
                            "hashes": { "sha1": "oldsha1", "sha512": "oldsha512" }
                          }
                        ]
                      },
                      {
                        "id": "verNew",
                        "project_id": "proj1",
                        "name": "v2.0.0",
                        "version_number": "2.0.0",
                        "changelog": "Updated for 1.21.1",
                        "game_versions": ["1.21.1"],
                        "loaders": ["neoforge"],
                        "date_published": "2025-11-12T12:00:00Z",
                        "featured": true,
                        "files": [
                          {
                            "url": "https://cdn.modrinth.com/data/proj1/versions/verNew/readme.txt",
                            "filename": "readme.txt",
                            "primary": false,
                            "size": 100
                          },
                          {
                            "url": "https://cdn.modrinth.com/data/proj1/versions/verNew/pack-2.0.mrpack",
                            "filename": "pack-2.0.mrpack",
                            "primary": true,
                            "size": 20480,
                            "hashes": { "sha1": "newsha1", "sha512": "newsha512" }
                          }
                        ]
                      }
                    ]
                    """.trimIndent(),
                )
            }
        }

        val allVersions = client.getModpackVersions("proj1", useMirror = true).getOrThrow()
        assertEquals(2, allVersions.size)
        assertEquals("verNew", allVersions[0].id)
        assertEquals("pack-2.0.mrpack", allVersions[0].fileName)
        assertEquals("newsha1", allVersions[0].sha1)
        assertEquals("newsha512", allVersions[0].sha512)
        assertTrue(allVersions[0].isFeatured)

        val filtered = client.getModpackVersions("proj1", mcVersion = "1.20.1", loader = "forge", useMirror = true).getOrThrow()
        assertEquals(1, filtered.size)
        assertEquals("verOld", filtered.single().id)
    }

    @Test
    fun `getModpackVersions prefers dedicated server mrpack over primary client mrpack when both exist`() = runTest {
        mirrorServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                [
                  {
                    "id": "6OMYdNAO",
                    "project_id": "l9m9tuPN",
                    "name": "Zombie Invade 100 Days v2.3",
                    "version_number": "2.3",
                    "game_versions": ["1.20.1"],
                    "loaders": ["forge"],
                    "date_published": "2025-12-10T00:00:00Z",
                    "files": [
                      {
                        "url": "https://cdn.modrinth.com/data/l9m9tuPN/versions/6OMYdNAO/Zombie%20Invade%20100%20Days%202.3.mrpack",
                        "filename": "Zombie Invade 100 Days 2.3.mrpack",
                        "primary": true,
                        "size": 29926597
                      },
                      {
                        "url": "https://cdn.modrinth.com/data/l9m9tuPN/versions/6OMYdNAO/Zombie%20Invade%20100%20Days%202.3%20%5Bserver%5D.mrpack",
                        "filename": "Zombie Invade 100 Days 2.3 [server].mrpack",
                        "primary": false,
                        "size": 10802022
                      }
                    ]
                  }
                ]
                """.trimIndent(),
            ),
        )

        val versions = client.getModpackVersions("l9m9tuPN", useMirror = true).getOrThrow()
        assertEquals(1, versions.size)
        assertEquals("Zombie Invade 100 Days 2.3 [server].mrpack", versions.single().fileName)
        assertEquals(10802022L, versions.single().fileSizeBytes)
    }
}
