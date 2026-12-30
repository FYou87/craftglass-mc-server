package com.craftglass.mcserver.modpack

import org.junit.Assert.assertEquals
import org.junit.Test

class MirrorEndpointResolverTest {

    private val resolver = MirrorEndpointResolver()

    @Test
    fun `modrinthApiUrls prioritizes MCIM mirror with official fallback when mirror enabled`() {
        val withMirror = resolver.modrinthApiUrls("search?query=create", useChinaMirror = true)
        assertEquals(
            listOf(
                "https://mod.mcimirror.top/modrinth/v2/search?query=create",
                "https://api.modrinth.com/v2/search?query=create",
            ),
            withMirror,
        )

        val direct = resolver.modrinthApiUrls("/search?query=create", useChinaMirror = false)
        assertEquals(
            listOf("https://api.modrinth.com/v2/search?query=create"),
            direct,
        )
    }

    @Test
    fun `resolveDownloadCandidates rewrites Modrinth CDN, Mojang, Forge, and NeoForge URLs with official fallback`() {
        val modrinthCandidates = resolver.resolveDownloadCandidates(
            listOf("https://cdn.modrinth.com/data/abc/versions/123/mod.jar"),
            useChinaMirror = true,
        )
        assertEquals(
            listOf(
                "https://mod.mcimirror.top/data/abc/versions/123/mod.jar",
                "https://cdn.modrinth.com/data/abc/versions/123/mod.jar",
            ),
            modrinthCandidates,
        )

        val mojangCandidates = resolver.resolveDownloadCandidates(
            listOf("https://piston-data.mojang.com/v1/objects/abc123/server.jar"),
            useChinaMirror = true,
        )
        assertEquals(
            listOf(
                "https://bmclapi2.bangbang93.com/v1/objects/abc123/server.jar",
                "https://piston-data.mojang.com/v1/objects/abc123/server.jar",
            ),
            mojangCandidates,
        )

        val mojangDirect = resolver.resolveDownloadCandidates(
            listOf("https://piston-data.mojang.com/v1/objects/abc123/server.jar"),
            useChinaMirror = false,
        )
        assertEquals(
            listOf("https://piston-data.mojang.com/v1/objects/abc123/server.jar"),
            mojangDirect,
        )

        val curseForgeCandidates = resolver.resolveDownloadCandidates(
            listOf("https://edge.forgecdn.net/files/4567/890/create.jar"),
            useChinaMirror = true,
        )
        assertEquals(
            listOf(
                "https://mod.mcimirror.top/files/4567/890/create.jar",
                "https://edge.forgecdn.net/files/4567/890/create.jar",
            ),
            curseForgeCandidates,
        )
    }

    @Test
    fun `fabricMetaUrls mirrors metadata via BMCLAPI but routes server jar directly to official Fabric Meta`() {
        val loaderMeta = resolver.fabricMetaUrls("versions/loader", useChinaMirror = true)
        assertEquals(
            listOf(
                "https://bmclapi2.bangbang93.com/fabric-meta/v2/versions/loader",
                "https://meta.fabricmc.net/v2/versions/loader",
            ),
            loaderMeta,
        )

        val directJar = resolver.fabricMetaUrls(
            "versions/loader/1.21.4/0.16.10/1.0.1/server/jar",
            useChinaMirror = true,
        )
        assertEquals(
            listOf("https://meta.fabricmc.net/v2/versions/loader/1.21.4/0.16.10/1.0.1/server/jar"),
            directJar,
        )
    }

    @Test
    fun `forge and neoforge installer URLs return multi-mirror China chain followed by official Maven`() {
        val forge = resolver.forgeInstallerUrls("1.20.1", "47.3.0", useChinaMirror = true)
        assertEquals(
            listOf(
                "https://mirrors.qlu.edu.cn/bmclapi/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar",
                "https://bmclapi2.bangbang93.com/maven/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar",
                "https://bmclapi2.bangbang93.com/forge/download?mcversion=1.20.1&version=47.3.0&category=installer&format=jar",
                "https://maven.creeperhost.net/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar",
                "https://maven.minecraftforge.net/net/minecraftforge/forge/1.20.1-47.3.0/forge-1.20.1-47.3.0-installer.jar",
            ),
            forge,
        )

        val forgeDirect = resolver.forgeInstallerUrls("1.19.2", "43.3.5", useChinaMirror = false)
        assertEquals(
            listOf(
                "https://maven.minecraftforge.net/net/minecraftforge/forge/1.19.2-43.3.5/forge-1.19.2-43.3.5-installer.jar",
                "https://maven.creeperhost.net/net/minecraftforge/forge/1.19.2-43.3.5/forge-1.19.2-43.3.5-installer.jar",
            ),
            forgeDirect,
        )

        val neoForge = resolver.neoForgeInstallerUrls("21.1.120", useChinaMirror = true)
        assertEquals(
            listOf(
                "https://mirrors.qlu.edu.cn/bmclapi/net/neoforged/neoforge/21.1.120/neoforge-21.1.120-installer.jar",
                "https://bmclapi2.bangbang93.com/maven/net/neoforged/neoforge/21.1.120/neoforge-21.1.120-installer.jar",
                "https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.120/neoforge-21.1.120-installer.jar",
            ),
            neoForge,
        )

        val neoForgeLegacy1201 = resolver.neoForgeInstallerUrls("47.1.106", useChinaMirror = true, mcVersion = "1.20.1")
        assertEquals(
            listOf(
                "https://mirrors.qlu.edu.cn/bmclapi/net/neoforged/forge/1.20.1-47.1.106/forge-1.20.1-47.1.106-installer.jar",
                "https://bmclapi2.bangbang93.com/maven/net/neoforged/forge/1.20.1-47.1.106/forge-1.20.1-47.1.106-installer.jar",
                "https://maven.neoforged.net/releases/net/neoforged/forge/1.20.1-47.1.106/forge-1.20.1-47.1.106-installer.jar",
            ),
            neoForgeLegacy1201,
        )
    }

    @Test
    fun `resolveMavenLibraryCandidates routes Maven Central libs via Aliyun first and Forge libs via direct OpenBMCLAPI first`() {
        val asmUrls = resolver.resolveMavenLibraryCandidates(
            mavenPath = "org/ow2/asm/asm/9.5/asm-9.5.jar",
            originalUrl = "https://maven.minecraftforge.net/org/ow2/asm/asm/9.5/asm-9.5.jar",
            useChinaMirror = true,
        )
        assertEquals("https://maven.aliyun.com/repository/public/org/ow2/asm/asm/9.5/asm-9.5.jar", asmUrls.first())
        assertEquals("https://maven.minecraftforge.net/org/ow2/asm/asm/9.5/asm-9.5.jar", asmUrls.last())

        val forgeToolUrls = resolver.resolveMavenLibraryCandidates(
            mavenPath = "net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
            originalUrl = "https://maven.minecraftforge.net/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
            useChinaMirror = true,
        )
        assertEquals(
            "https://mirrors.qlu.edu.cn/bmclapi/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
            forgeToolUrls.first(),
        )
        assertEquals(
            "https://maven.minecraftforge.net/net/minecraftforge/installertools/1.3.0/installertools-1.3.0.jar",
            forgeToolUrls.last(),
        )
    }

    @Test
    fun `customMirrorBase prepends custom proxy before built-in mirror and official URL and updates live`() {
        val customResolver = MirrorEndpointResolver(customMirrorBase = "https://my-proxy.example.com/")
        val urls = customResolver.resolveDownloadCandidates(
            listOf("https://cdn.modrinth.com/data/x/y/z.jar"),
            useChinaMirror = true,
        )
        assertEquals(
            listOf(
                "https://my-proxy.example.com/https://cdn.modrinth.com/data/x/y/z.jar",
                "https://mod.mcimirror.top/data/x/y/z.jar",
                "https://cdn.modrinth.com/data/x/y/z.jar",
            ),
            urls,
        )

        // Updating customMirrorBase at runtime takes effect immediately without recreating resolver
        customResolver.customMirrorBase = ""
        val afterClear = customResolver.resolveDownloadCandidates(
            listOf("https://cdn.modrinth.com/data/x/y/z.jar"),
            useChinaMirror = true,
        )
        assertEquals(
            listOf(
                "https://mod.mcimirror.top/data/x/y/z.jar",
                "https://cdn.modrinth.com/data/x/y/z.jar",
            ),
            afterClear,
        )
    }
}
