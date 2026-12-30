package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.JreVersion
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class JreAndArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun jreDownloadSpecResolvesAbisAndMirrorFallbackOrder() {
        assertEquals("arm64-v8a", JreDownloadSpec.resolveBestAbi(listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("armeabi-v7a", JreDownloadSpec.resolveBestAbi(listOf("armeabi-v7a")))
        assertEquals("x86_64", JreDownloadSpec.resolveBestAbi(listOf("x86_64", "x86")))

        val withMirror = JreDownloadSpec.buildCandidateUrls(
            version = JreVersion.JAVA_21,
            abi = "arm64-v8a",
            useChinaMirror = true,
            customMirrorUrl = "https://my-proxy.example.com",
        )
        // Custom mirror first, then China proxies, then direct GitHub URLs as fallback
        assertTrue(withMirror.first().startsWith("https://my-proxy.example.com/https://github.com/"))
        assertTrue(withMirror.any { it.startsWith("https://gh-proxy.com/https://github.com/") })
        assertTrue(
            withMirror.last().startsWith("https://github.com/AngelAuraMC/angelauramc-openjdk-build/")
        )

        val directJre17 = JreDownloadSpec.buildCandidateUrls(
            version = JreVersion.JAVA_17,
            abi = "arm64-v8a",
            useChinaMirror = false,
        )
        assertTrue(directJre17.all { it.startsWith("https://github.com/") })
        assertTrue(directJre17.any { it.contains("AngelAuraMC/angelauramc-openjdk-build") })
        assertTrue(directJre17.any { it.contains("PojavLauncherTeam/android-openjdk-build-multiarch") })
    }

    @Test
    fun archiveExtractorHandlesTarXzAndUnwrapsTopLevelJreFolder() {
        val tarXz = File(tempFolder.root, "mock-jre21.tar.xz")
        FileOutputStream(tarXz).use { fos ->
            XZCompressorOutputStream(fos).use { xzos ->
                TarArchiveOutputStream(xzos).use { tarOut ->
                    val content = "#!/bin/sh\necho java\n".toByteArray()
                    val entry = TarArchiveEntry("jdk-21.0.4/bin/java").apply {
                        size = content.size.toLong()
                        mode = 0b111_101_101 // 0755
                    }
                    tarOut.putArchiveEntry(entry)
                    tarOut.write(content)
                    tarOut.closeArchiveEntry()
                }
            }
        }

        val dest = File(tempFolder.root, "extracted-jre")
        val count = ArchiveExtractor.extract(tarXz, dest, fileNameHint = "opaque_saf_name")
        assertEquals(1, count)

        ArchiveExtractor.unwrapSingleTopLevelDirectoryIfNeeded(dest, "bin/java")
        val javaBin = File(dest, "bin/java")
        assertTrue(javaBin.isFile)
        assertTrue(javaBin.readText().contains("echo java"))
    }

    @Test(expected = SecurityException::class)
    fun archiveExtractorBlocksZipSlipPathTraversal() {
        val maliciousZip = File(tempFolder.root, "evil.zip")
        ZipOutputStream(FileOutputStream(maliciousZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escaped.txt"))
            zos.write("pwn".toByteArray())
            zos.closeEntry()
        }

        val dest = File(tempFolder.root, "safe-dest")
        ArchiveExtractor.extract(maliciousZip, dest)
    }

    @Test
    fun networkUtilsDetectsPortAvailabilityAndPrivateIps() {
        assertTrue(NetworkUtils.isPrivateIpv4("192.168.1.50"))
        assertTrue(NetworkUtils.isPrivateIpv4("10.0.0.5"))
        assertTrue(NetworkUtils.isPrivateIpv4("172.20.10.2"))
        assertFalse(NetworkUtils.isPrivateIpv4("8.8.8.8"))

        assertEquals("192.168.1.10:25565", NetworkUtils.formatLanEndpoint("192.168.1.10", 25565))
        assertEquals("127.0.0.1:25565", NetworkUtils.formatLanEndpoint(null, 25565))

        val boundPort: Int
        ServerSocket(0).use { socket ->
            boundPort = socket.localPort
            assertFalse(NetworkUtils.isPortAvailable(boundPort))
        }
        assertTrue(NetworkUtils.isPortAvailable(boundPort))
    }

    @Test
    fun arm64HeapTaggingFixGeneratesValid16KbAlignedElfAndActivatesOnlyOnArm64Api30Plus() {
        val bytes = Arm64HeapTaggingFix.buildElfBytes()
        // ELF64 little-endian AArch64 ET_DYN magic & header checks
        assertTrue(bytes.size >= 0x4000)
        assertEquals(0x7F.toByte(), bytes[0])
        assertEquals('E'.code.toByte(), bytes[1])
        assertEquals('L'.code.toByte(), bytes[2])
        assertEquals('F'.code.toByte(), bytes[3])
        assertEquals(2.toByte(), bytes[4]) // ELFCLASS64
        assertEquals(1.toByte(), bytes[5]) // ELFDATA2LSB
        assertEquals(3, (bytes[16].toInt() and 0xFF) or ((bytes[17].toInt() and 0xFF) shl 8)) // ET_DYN
        assertEquals(183, (bytes[18].toInt() and 0xFF) or ((bytes[19].toInt() and 0xFF) shl 8)) // EM_AARCH64

        val ascii = String(bytes, Charsets.ISO_8859_1)
        assertTrue(ascii.contains("libc.so"))
        assertTrue(ascii.contains("mallopt"))
        assertTrue(ascii.contains("android_mallopt"))

        // Byte-exact match against the live Redmi K40 (Android 13 ARM64) verified shim
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(16920, bytes.size)
        assertEquals("aada993af9816ae0808832b0450b55f2bdeb89cb000306098cda603f9675ee08", sha256)

        val root = File(tempFolder.root, "runtimes")
        // Disabled on API < 30 and non-arm64 ABIs
        assertEquals(null, Arm64HeapTaggingFix.ensureInstalled(root, "arm64-v8a", androidSdkInt = 29))
        assertEquals(null, Arm64HeapTaggingFix.ensureInstalled(root, "armeabi-v7a", androidSdkInt = 33))
        assertEquals(null, Arm64HeapTaggingFix.ensureInstalled(root, "x86_64", androidSdkInt = 33))

        // Materialized cleanly on arm64-v8a API 30+
        val installed = Arm64HeapTaggingFix.ensureInstalled(root, "arm64-v8a", androidSdkInt = 33)
        assertTrue(installed != null && installed.isFile)
        assertEquals(Arm64HeapTaggingFix.LIB_FILE_NAME, installed!!.name)
        assertEquals(bytes.size.toLong(), installed.length())
    }
}
