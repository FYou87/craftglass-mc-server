package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.TunnelEngineType
import com.craftglass.mcserver.model.TunnelProfile
import com.craftglass.mcserver.model.TunnelStatus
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

class TunnelManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun networkUtilsFormatsHostPortAndClassifiesGlobalPublicIpv6() {
        assertEquals("192.168.1.5:25565", NetworkUtils.formatHostPort("192.168.1.5", 25565))
        assertEquals("play.example.com:25565", NetworkUtils.formatHostPort("play.example.com", 25565))
        assertEquals("[240e:390:1a2b::1]:25565", NetworkUtils.formatHostPort("240e:390:1a2b::1", 25565))
        assertEquals("[240e:390:1a2b::1]:25565", NetworkUtils.formatHostPort("[240e:390:1a2b::1]", 25565))
        assertEquals("[2409:8a00::1234]:25570", NetworkUtils.formatHostPort("2409:8a00::1234%wlan0", 25570))

        // Global unicast IPv6 (China Telecom / China Mobile / China Unicom / global 2000::/3)
        assertTrue(NetworkUtils.isGlobalUnicastIpv6("240e:390:1234:5678::1"))
        assertTrue(NetworkUtils.isGlobalUnicastIpv6("2409:8a00:1234::abcd%rmnet0"))
        assertTrue(NetworkUtils.isGlobalUnicastIpv6("2606:4700:4700::1111"))

        // Non-public IPv6 ranges MUST be rejected
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("::1")) // loopback
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("fe80::1%wlan0")) // link-local
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("fc00::1")) // ULA
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("fd12:3456:789a::1")) // ULA
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("ff02::1")) // multicast
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("::ffff:192.168.1.1")) // IPv4-mapped
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("2001:db8::1")) // RFC 3849 documentation
        assertFalse(NetworkUtils.isGlobalUnicastIpv6("192.168.1.1")) // IPv4
    }

    @Test
    fun buildFrpcTomlGeneratesStructuredTomlAndExpandsRawConfigPlaceholders() {
        val structured = TunnelProfile(
            id = "frp1",
            name = "My FRP",
            engineType = TunnelEngineType.FRPC_TOML,
            serverAddr = "frp.example.com",
            serverPort = 7000,
            authToken = "secret-token",
            tunnelProtocol = "tcp",
            remotePort = 25580,
            proxyName = "mc-smp",
        )
        val toml = TunnelManager.buildFrpcToml(structured, effectiveLocalPort = 25566, resolvedServerIp = "203.0.113.10")
        assertTrue(toml.contains("serverAddr = \"203.0.113.10\""))
        assertTrue(toml.contains("serverPort = 7000"))
        assertTrue(toml.contains("auth.method = \"token\""))
        assertTrue(toml.contains("auth.token = \"secret-token\""))
        assertTrue(toml.contains("name = \"mc-smp\""))
        assertTrue(toml.contains("type = \"tcp\""))
        assertTrue(toml.contains("localIP = \"127.0.0.1\""))
        assertTrue(toml.contains("localPort = 25566"))
        assertTrue(toml.contains("remotePort = 25580"))

        val rawOverride = structured.copy(
            rawConfig = "serverAddr = \"{server_addr}\"\nlocalPort = {local_port}\ntoken = \"{token}\"\n",
        )
        val expandedRaw = TunnelManager.buildFrpcToml(rawOverride, effectiveLocalPort = 25577, resolvedServerIp = "198.51.100.5")
        assertEquals(
            "serverAddr = \"198.51.100.5\"\nlocalPort = 25577\ntoken = \"secret-token\"\n",
            expandedRaw,
        )
    }

    @Test
    fun tokenizeArgsExpandPlaceholdersAndBuildCommandCoverAllFourEngines() {
        val tokens = TunnelManager.tokenizeArgs("""-f "my token:12345" --label 'Sakura Node' -p 25565""")
        assertEquals(listOf("-f", "my token:12345", "--label", "Sakura Node", "-p", "25565"), tokens)

        val frpcBin = File(tempFolder.root, "frpc")
        val npcBin = File(tempFolder.root, "npc")
        val customBin = File(tempFolder.root, "custom_client")
        val cfgFile = File(tempFolder.root, "frpc.toml")

        // 1. FRPC_TOML
        val tomlProfile = TunnelProfile(id = "p1", name = "FRP", engineType = TunnelEngineType.FRPC_TOML)
        assertEquals(
            listOf(frpcBin.absolutePath, "-c", cfgFile.absolutePath),
            TunnelManager.buildCommand(frpcBin, tomlProfile, 25565, cfgFile, "203.0.113.1"),
        )

        // 2. FRPC_ARGS (SakuraFrp / OpenFrp)
        val argsProfile = TunnelProfile(
            id = "p2",
            name = "OpenFrp",
            engineType = TunnelEngineType.FRPC_ARGS,
            authToken = "tok_abc",
            customArgs = "-u {token} -p 1001 --local-port={local_port}",
        )
        assertEquals(
            listOf(frpcBin.absolutePath, "-u", "tok_abc", "-p", "1001", "--local-port=25570"),
            TunnelManager.buildCommand(frpcBin, argsProfile, 25570, null, ""),
        )

        // 3. NPC
        val npcProfile = TunnelProfile(
            id = "p3",
            name = "My NPS",
            engineType = TunnelEngineType.NPC,
            serverAddr = "nps.example.com",
            serverPort = 8024,
            authToken = "vkey_999",
            tunnelProtocol = "tls",
            customArgs = "-log_level=3",
        )
        assertEquals(
            listOf(npcBin.absolutePath, "-server=nps.example.com:8024", "-vkey=vkey_999", "-type=tls", "-log_level=3"),
            TunnelManager.buildCommand(npcBin, npcProfile, 25565, null, "nps.example.com"),
        )

        // 4. CUSTOM_BINARY
        val customProfile = TunnelProfile(
            id = "p4",
            name = "Custom Provider",
            engineType = TunnelEngineType.CUSTOM_BINARY,
            serverAddr = "relay.example.net",
            serverPort = 9000,
            remotePort = 30000,
            authToken = "mykey",
            customArgs = "--connect {server_addr}:{server_port} --forward 127.0.0.1:{local_port} --remote {remote_port} --token \"{token}\"",
        )
        assertEquals(
            listOf(
                customBin.absolutePath,
                "--connect",
                "198.51.100.8:9000",
                "--forward",
                "127.0.0.1:25568",
                "--remote",
                "30000",
                "--token",
                "mykey",
            ),
            TunnelManager.buildCommand(customBin, customProfile, 25568, null, "198.51.100.8"),
        )
    }

    @Test
    fun profileCrudPersistsAtomicallyAndImportsLocalElfBinary() = runTest {
        val manager1 = TunnelManager(filesDir = tempFolder.root, cacheDir = File(tempFolder.root, "cache"))
        val p1 = TunnelProfile(
            id = "nps-home",
            name = "自建 NPS",
            providerLabel = "NPS",
            engineType = TunnelEngineType.NPC,
            serverAddr = "nps.example.org",
            serverPort = 8024,
            authToken = "test-vkey",
            publicAddress = "mc.example.org:25565",
            autoStartWithServer = true,
        )
        val p2 = TunnelProfile(
            id = "frp-backup",
            name = "备用 FRP",
            engineType = TunnelEngineType.FRPC_TOML,
            serverAddr = "frp.example.org",
            autoStartWithServer = true,
        )

        manager1.saveProfile(p1)
        manager1.saveProfile(p2)

        // Only one profile remains autoStartWithServer at a time
        val reloaded = TunnelManager(filesDir = tempFolder.root, cacheDir = File(tempFolder.root, "cache"))
        assertEquals(2, reloaded.getAllProfiles().size)
        assertEquals("frp-backup", reloaded.findAutoStartProfile()?.id)
        assertFalse(reloaded.getProfileById("nps-home")!!.autoStartWithServer)

        // Import raw ELF binary for npc
        val fakeElf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)
        val imported = reloaded.importLocalBinary(
            binaryKeyOrProfileId = TunnelBinarySpec.BINARY_NPC,
            isCustomProfile = false,
            inputStream = ByteArrayInputStream(fakeElf),
            fileName = "npc",
        ).getOrThrow()
        assertTrue(imported.isFile)
        assertTrue(reloaded.binaries.value[TunnelBinarySpec.BINARY_NPC]?.installed == true)

        assertTrue(reloaded.deleteProfile("nps-home"))
        assertNull(reloaded.getProfileById("nps-home"))
        assertNotNull(reloaded.getProfileById("frp-backup"))
    }

    @Test
    fun parseLogLineDetectsConnectedPublicAddressAndFatalErrors() {
        val frpcOk = TunnelManager.parseLogLineForState(
            "2026/12/31 11:20:00 [I] [control.go:180] [abc] [minecraft] start proxy success"
        )
        assertEquals(TunnelStatus.CONNECTED, frpcOk.detectedStatus)
        assertFalse(frpcOk.isError)

        val npcOk = TunnelManager.parseLogLineForState(
            "2026/12/31 11:20:01 Successful connection with server 203.0.113.1:8024"
        )
        assertEquals(TunnelStatus.CONNECTED, npcOk.detectedStatus)
        assertFalse(npcOk.isError)

        val withAddr = TunnelManager.parseLogLineForState(
            "[I] 隧道启动成功 公网地址: play.example.com:25588"
        )
        assertEquals(TunnelStatus.CONNECTED, withAddr.detectedStatus)
        assertEquals("play.example.com:25588", withAddr.detectedPublicAddress)

        val withIpv6Addr = TunnelManager.parseLogLineForState(
            "[I] Tunnel started remote_addr=[240e:390:1234::1]:25565"
        )
        assertEquals(TunnelStatus.CONNECTED, withIpv6Addr.detectedStatus)
        assertEquals("[240e:390:1234::1]:25565", withIpv6Addr.detectedPublicAddress)

        val authErr = TunnelManager.parseLogLineForState(
            "2026/12/31 11:20:02 [E] [service.go:299] login to server failed: token in login doesn't match token from configuration"
        )
        assertEquals(TunnelStatus.ERROR, authErr.detectedStatus)
        assertTrue(authErr.isError)

        val npcErr = TunnelManager.parseLogLineForState(
            "2026/12/31 11:20:03 [E] Validation key is incorrect"
        )
        assertEquals(TunnelStatus.ERROR, npcErr.detectedStatus)
        assertTrue(npcErr.isError)
    }

    @Test
    fun tunnelBinarySpecGeneratesMirrorFirstAndDirectFallbackUrls() {
        val frpcArm64 = TunnelBinarySpec.buildCandidateUrls(
            binaryKey = TunnelBinarySpec.BINARY_FRPC,
            abi = "arm64-v8a",
            useChinaMirror = true,
            customMirrorUrl = "https://proxy.example.com",
        )
        assertTrue(frpcArm64.first().startsWith("https://proxy.example.com/https://github.com/fatedier/frp/"))
        assertTrue(frpcArm64.any { it.startsWith("https://gh-proxy.com/https://github.com/fatedier/frp/") })
        assertTrue(frpcArm64.any { it.endsWith("android_arm64.tar.gz") })
        assertTrue(frpcArm64.any { it.endsWith("linux_arm64.tar.gz") })
        assertTrue(frpcArm64.last().startsWith("https://github.com/fatedier/frp/"))

        val npcX64Direct = TunnelBinarySpec.buildCandidateUrls(
            binaryKey = TunnelBinarySpec.BINARY_NPC,
            abi = "x86_64",
            useChinaMirror = false,
        )
        assertTrue(npcX64Direct.all { it.startsWith("https://github.com/") })
        assertTrue(npcX64Direct.any { it.contains("djylb/nps") && it.endsWith("linux_amd64_client.tar.gz") })
        assertTrue(npcX64Direct.any { it.contains("ehang-io/nps") && it.endsWith("linux_amd64_client.tar.gz") })
    }
}
