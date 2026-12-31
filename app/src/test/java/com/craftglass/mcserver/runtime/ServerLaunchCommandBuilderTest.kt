package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.ServerInstance
import com.craftglass.mcserver.model.ServerLaunchMode
import com.craftglass.mcserver.model.ServerLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerLaunchCommandBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createMockJre(): Pair<File, File> {
        val jreHome = File(tempFolder.root, "runtimes/jre21").apply { mkdirs() }
        File(jreHome, "bin").mkdirs()
        File(jreHome, "lib/server").mkdirs()
        File(jreHome, "lib/jli").mkdirs()
        val javaBin = File(jreHome, "bin/java").apply { writeText("stub") }
        return jreHome to javaBin
    }

    @Test
    fun buildsJarLaunchCommandAndBionicEnvironment() {
        val (jreHome, javaBin) = createMockJre()
        val serverDir = File(tempFolder.root, "servers/paper1").apply { mkdirs() }
        File(serverDir, "paper-1.21.1.jar").writeText("jar")
        val tmpDir = File(serverDir, ".tmp")

        val instance = ServerInstance(
            id = "paper1",
            name = "Paper Test",
            mcVersion = "1.21.1",
            loader = ServerLoader.PAPER,
            launchMode = ServerLaunchMode.JAR,
            jarFileName = "paper-1.21.1.jar",
            minRamMb = 512,
            maxRamMb = 1536,
            customJvmArgs = listOf("-Dusing.aikars.flags=true"),
        )

        val result = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = instance,
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
            tempDir = tmpDir,
            baseEnv = mapOf("PATH" to "/system/bin"),
        )
        assertTrue(result.isSuccess)
        val spec = result.getOrThrow()

        assertEquals(ServerLaunchMode.JAR, spec.resolvedLaunchMode)
        assertEquals("paper-1.21.1.jar", spec.resolvedTargetPath)
        assertEquals(javaBin.absolutePath, spec.command.first())
        assertTrue(spec.command.contains("-Xms512M"))
        assertTrue(spec.command.contains("-Xmx1536M"))
        assertTrue(spec.command.contains("-XX:+UseG1GC"))
        assertTrue(spec.command.contains("-XX:G1HeapRegionSize=4M"))
        assertTrue(spec.command.contains("-XX:+PerfDisableSharedMem"))
        assertTrue(spec.command.contains("-Djava.net.preferIPv4Stack=false"))
        assertTrue(spec.command.contains("-Djava.net.preferIPv6Addresses=false"))
        assertFalse(spec.command.contains("-Djava.net.preferIPv4Stack=true"))
        assertTrue(spec.command.contains("-Djava.io.tmpdir=${tmpDir.absolutePath}"))
        assertTrue(spec.command.contains("-Dusing.aikars.flags=true"))
        // Must avoid AlwaysPreTouch on mobile to prevent Android LMK OOM kills
        assertFalse(spec.command.contains("-XX:+AlwaysPreTouch"))

        val jarIdx = spec.command.indexOf("-jar")
        assertTrue(jarIdx > 0)
        assertEquals("paper-1.21.1.jar", spec.command[jarIdx + 1])
        assertEquals("nogui", spec.command.last())

        // Environment verification
        assertEquals(jreHome.absolutePath, spec.environment["JAVA_HOME"])
        assertEquals(tmpDir.absolutePath, spec.environment["TMPDIR"])
        val ld = spec.environment["LD_LIBRARY_PATH"].orEmpty()
        assertTrue(ld.contains(File(jreHome, "lib/server").absolutePath))
        assertTrue(ld.contains(File(jreHome, "lib/jli").absolutePath))
        assertTrue(ld.contains(File(jreHome, "lib").absolutePath))
        assertTrue(spec.environment["PATH"].orEmpty().startsWith(File(jreHome, "bin").absolutePath))

        // LD_PRELOAD propagation when heap-tagging shim is provided
        val preloadFile = File(tempFolder.root, "libcraftglass_notags.so").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val envWithPreload = ServerLaunchCommandBuilder.buildJreEnvironment(
            jreHome = jreHome,
            tempDir = tmpDir,
            baseEnv = mapOf("LD_PRELOAD" to "/vendor/lib64/existing.so"),
            preloadLib = preloadFile,
        )
        assertEquals(
            "${preloadFile.absolutePath}:/vendor/lib64/existing.so",
            envWithPreload["LD_PRELOAD"],
        )
    }

    @Test
    fun buildsForgeAndNeoForgeArgsFileCommandAndAutoDiscoversUnixArgs() {
        val (jreHome, javaBin) = createMockJre()
        val serverDir = File(tempFolder.root, "servers/neoforge1").apply { mkdirs() }
        val unixArgs = File(
            serverDir,
            "libraries/net/neoforged/neoforge/21.1.72/unix_args.txt",
        ).apply {
            parentFile?.mkdirs()
            writeText("-p libraries/...\n")
        }
        assertTrue(unixArgs.isFile)

        // Even with argsFilePath == null, ARGS_FILE mode auto-discovers libraries/.../unix_args.txt
        val instance = ServerInstance(
            id = "neoforge1",
            name = "NeoForge Pack",
            mcVersion = "1.21.1",
            loader = ServerLoader.NEOFORGE,
            launchMode = ServerLaunchMode.ARGS_FILE,
            argsFilePath = null,
            minRamMb = 1024,
            maxRamMb = 2048,
        )

        val spec = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = instance,
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
        ).getOrThrow()

        assertEquals(ServerLaunchMode.ARGS_FILE, spec.resolvedLaunchMode)
        assertEquals(
            "libraries/net/neoforged/neoforge/21.1.72/unix_args.txt",
            spec.resolvedTargetPath,
        )
        assertTrue(spec.command.contains("-XX:G1HeapRegionSize=8M"))
        assertTrue(spec.command.contains("@libraries/net/neoforged/neoforge/21.1.72/unix_args.txt"))
        assertFalse(spec.command.contains("-jar"))
        assertEquals("nogui", spec.command.last())
    }

    @Test
    fun jarModeAutoFallsBackToUnixArgsWhenServerJarMissing() {
        val (jreHome, javaBin) = createMockJre()
        val serverDir = File(tempFolder.root, "servers/forge1201").apply { mkdirs() }
        File(serverDir, "libraries/net/minecraftforge/forge/1.20.1-47.3.0/unix_args.txt").apply {
            parentFile?.mkdirs()
            writeText("--add-modules ALL-MODULE-PATH\n")
        }

        val instance = ServerInstance(
            id = "forge1201",
            name = "Forge 1.20.1",
            mcVersion = "1.20.1",
            loader = ServerLoader.FORGE,
            launchMode = ServerLaunchMode.JAR,
            jarFileName = "server.jar",
        )

        val spec = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = instance,
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
        ).getOrThrow()

        assertEquals(ServerLaunchMode.ARGS_FILE, spec.resolvedLaunchMode)
        assertTrue(spec.command.contains("@libraries/net/minecraftforge/forge/1.20.1-47.3.0/unix_args.txt"))
    }

    @Test
    fun discoverServerJarPrefersRunnableJarOverInstallerJar() {
        val serverDir = File(tempFolder.root, "servers/fabric1").apply { mkdirs() }
        File(serverDir, "forge-1.20.1-installer.jar").writeText("installer-big-file-content")
        File(serverDir, "fabric-server-launch.jar").writeText("launch")

        val discovered = ServerLaunchCommandBuilder.discoverServerJar(serverDir, "missing.jar")
        assertEquals("fabric-server-launch.jar", discovered)
    }

    @Test
    fun runServerInstallerValidatesMissingInputsCleanly() = runTest {
        val workDir = File(tempFolder.root, "installer-work").apply { mkdirs() }
        val result = ServerLaunchCommandBuilder.runServerInstaller(
            javaBin = File(workDir, "missing-java"),
            installerJar = File(workDir, "installer.jar"),
            workDir = workDir,
        )
        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull()?.message)
    }

    @Test
    fun runServerInstallerCancelsPromptlyAndPropagatesCancellationException() = runBlocking {
        val javaHomeProp = System.getProperty("java.home") ?: return@runBlocking
        val javaHome = File(javaHomeProp)
        val isWindows = (System.getProperty("os.name") ?: "").lowercase().contains("win")
        val hostJava = File(javaHome, if (isWindows) "bin/java.exe" else "bin/java")
        if (!hostJava.isFile) return@runBlocking

        val workDir = File(tempFolder.root, "cancel-work").apply { mkdirs() }
        val dummyJar = File(workDir, "dummy-installer.jar").apply { writeText("stub") }
        // Run jshell or a tiny long-sleeping Java process via -version? Use `-X`? Better: run a real
        // java process executing a compiled/inline source file (`java Sleep.java`) via extraArgs!
        val sleepScript = File(workDir, "SleepInstaller.java").apply {
            writeText(
                """
                public class SleepInstaller {
                    public static void main(String[] args) throws Exception {
                        System.out.println("STARTED_SLEEP");
                        System.out.flush();
                        Thread.sleep(60000);
                    }
                }
                """.trimIndent()
            )
        }

        // Launch java with SleepInstaller.java using a Process via runServerInstaller would pass `-jar dummyJar`,
        // so test runServerInstaller with a real executable JAR created in tempFolder.
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        val javac = File(javaHome, if (isWindows) "bin/javac.exe" else "bin/javac")
        if (!javac.isFile) return@runBlocking
        val compileExit = ProcessBuilder(
            javac.absolutePath, "-d", classesDir.absolutePath, sleepScript.absolutePath
        ).start().waitFor()
        assertEquals(0, compileExit)

        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.MAIN_CLASS] = "SleepInstaller"
        }
        java.util.jar.JarOutputStream(dummyJar.outputStream(), manifest).use { jos ->
            val clsFile = File(classesDir, "SleepInstaller.class")
            jos.putNextEntry(java.util.jar.JarEntry("SleepInstaller.class"))
            jos.write(clsFile.readBytes())
            jos.closeEntry()
        }

        var caughtCancellation = false
        val startedAt = System.currentTimeMillis()
        val job = launch(Dispatchers.Default) {
            try {
                ServerLaunchCommandBuilder.runServerInstaller(
                    javaBin = hostJava,
                    installerJar = dummyJar,
                    workDir = workDir,
                    jreHome = javaHome,
                    extraArgs = emptyList(),
                    timeoutMs = 60_000L,
                )
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }

        delay(450)
        job.cancel()
        job.join()
        val elapsedMs = System.currentTimeMillis() - startedAt
        assertTrue("Expected CancellationException to be propagated", caughtCancellation)
        assertTrue("Expected prompt cancellation (< 5000ms), took ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun runServerInstallerPassesPreferIpv4AndMirrorFlag() = runBlocking {
        val javaHomeProp = System.getProperty("java.home") ?: return@runBlocking
        val javaHome = File(javaHomeProp)
        val isWindows = (System.getProperty("os.name") ?: "").lowercase().contains("win")
        val hostJava = File(javaHome, if (isWindows) "bin/java.exe" else "bin/java")
        val javac = File(javaHome, if (isWindows) "bin/javac.exe" else "bin/javac")
        if (!hostJava.isFile || !javac.isFile) return@runBlocking

        val workDir = File(tempFolder.root, "echo-installer").apply { mkdirs() }
        val src = File(workDir, "EchoInstaller.java").apply {
            writeText(
                """
                public class EchoInstaller {
                    public static void main(String[] args) {
                        System.out.println("IPV4=" + System.getProperty("java.net.preferIPv4Stack"));
                        System.out.println("ARGS=" + String.join(" ", args));
                    }
                }
                """.trimIndent()
            )
        }
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        assertEquals(0, ProcessBuilder(javac.absolutePath, "-d", classesDir.absolutePath, src.absolutePath).start().waitFor())

        val jarFile = File(workDir, "echo-installer.jar")
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.MAIN_CLASS] = "EchoInstaller"
        }
        java.util.jar.JarOutputStream(jarFile.outputStream(), manifest).use { jos ->
            jos.putNextEntry(java.util.jar.JarEntry("EchoInstaller.class"))
            jos.write(File(classesDir, "EchoInstaller.class").readBytes())
            jos.closeEntry()
        }

        val captured = mutableListOf<String>()
        val result = ServerLaunchCommandBuilder.runServerInstaller(
            javaBin = hostJava,
            installerJar = jarFile,
            workDir = workDir,
            jreHome = javaHome,
            extraArgs = listOf("--installServer"),
            mirrorUrl = "https://bmclapi2.bangbang93.com/maven/",
            onOutputLine = { captured.add(it) },
        ).getOrThrow()

        assertEquals(0, result.exitCode)
        assertTrue(captured.contains("IPV4=true"))
        assertTrue(captured.contains("ARGS=--installServer --mirror https://bmclapi2.bangbang93.com/maven/"))
    }

    @Test
    fun runServerInstallerRetainsLast2000LinesAndSurfacesRealFailureTail() = runBlocking {
        val javaHomeProp = System.getProperty("java.home") ?: return@runBlocking
        val javaHome = File(javaHomeProp)
        val isWindows = (System.getProperty("os.name") ?: "").lowercase().contains("win")
        val hostJava = File(javaHome, if (isWindows) "bin/java.exe" else "bin/java")
        val javac = File(javaHome, if (isWindows) "bin/javac.exe" else "bin/javac")
        if (!hostJava.isFile || !javac.isFile) return@runBlocking

        val workDir = File(tempFolder.root, "tail-installer").apply { mkdirs() }
        val src = File(workDir, "VerboseFailInstaller.java").apply {
            writeText(
                """
                public class VerboseFailInstaller {
                    public static void main(String[] args) {
                        for (int i = 1; i <= 2500; i++) {
                            System.out.println("Processing entry #" + i);
                        }
                        System.out.println("FATAL_TAIL_MARKER: Processor failed invalid output");
                        System.exit(1);
                    }
                }
                """.trimIndent()
            )
        }
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        assertEquals(0, ProcessBuilder(javac.absolutePath, "-d", classesDir.absolutePath, src.absolutePath).start().waitFor())

        val jarFile = File(workDir, "verbose-fail.jar")
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.MAIN_CLASS] = "VerboseFailInstaller"
        }
        java.util.jar.JarOutputStream(jarFile.outputStream(), manifest).use { jos ->
            jos.putNextEntry(java.util.jar.JarEntry("VerboseFailInstaller.class"))
            jos.write(File(classesDir, "VerboseFailInstaller.class").readBytes())
            jos.closeEntry()
        }

        val result = ServerLaunchCommandBuilder.runServerInstaller(
            javaBin = hostJava,
            installerJar = jarFile,
            workDir = workDir,
            jreHome = javaHome,
            extraArgs = emptyList(),
        )
        assertTrue(result.isFailure)
        val msg = result.exceptionOrNull()?.message.orEmpty()
        assertTrue("Expected tail error marker in message, got: $msg", msg.contains("FATAL_TAIL_MARKER"))
        assertTrue("Expected late line #2500 in tail, got: $msg", msg.contains("Processing entry #2500"))
    }

    @Test
    fun ipv6ToggleControlsDualStackAndIpv4OnlyJvmFlags() {
        val (jreHome, javaBin) = createMockJre()
        val serverDir = File(tempFolder.root, "servers/ipv6test").apply { mkdirs() }
        File(serverDir, "server.jar").writeText("jar")

        val base = ServerInstance(
            id = "ipv6test",
            name = "IPv6 Toggle Test",
            mcVersion = "1.21.1",
            loader = ServerLoader.PAPER,
            jarFileName = "server.jar",
        )

        // Default & legacy Gson null -> dual-stack enabled
        val legacyNullSpec = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = base.copy(enableIpv6 = null),
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
        ).getOrThrow()
        assertTrue(legacyNullSpec.command.contains("-Djava.net.preferIPv4Stack=false"))
        assertTrue(legacyNullSpec.command.contains("-Djava.net.preferIPv6Addresses=false"))
        assertFalse(legacyNullSpec.command.contains("-Djava.net.preferIPv4Stack=true"))

        // Explicitly disabled -> IPv4-only stack
        val ipv4OnlySpec = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = base.copy(enableIpv6 = false),
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
        ).getOrThrow()
        assertTrue(ipv4OnlySpec.command.contains("-Djava.net.preferIPv4Stack=true"))
        assertFalse(ipv4OnlySpec.command.contains("-Djava.net.preferIPv4Stack=false"))

        // Explicit custom JVM arg overrides toggle without conflicting duplicate
        val customOverrideSpec = ServerLaunchCommandBuilder.buildLaunchSpec(
            instance = base.copy(enableIpv6 = true, customJvmArgs = listOf("-Djava.net.preferIPv4Stack=true")),
            javaBinary = javaBin,
            jreHome = jreHome,
            serverDir = serverDir,
        ).getOrThrow()
        assertTrue(customOverrideSpec.command.contains("-Djava.net.preferIPv4Stack=true"))
        assertFalse(customOverrideSpec.command.contains("-Djava.net.preferIPv4Stack=false"))
    }
}
