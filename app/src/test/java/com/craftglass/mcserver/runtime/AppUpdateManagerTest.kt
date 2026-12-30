package com.craftglass.mcserver.runtime

import com.craftglass.mcserver.model.AppUpdateInfo
import com.craftglass.mcserver.model.UpdateCheckState
import com.craftglass.mcserver.model.UpdateDownloadState
import com.craftglass.mcserver.modpack.HttpHelper
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AppUpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun compareSemverHandlesPrefixesMultiDigitsAndPrereleases() {
        assertTrue(AppUpdateManager.compareSemver("v1.0.1", "1.0.0") > 0)
        assertTrue(AppUpdateManager.compareSemver("1.10.0", "1.2.0") > 0)
        assertTrue(AppUpdateManager.compareSemver("2.0.0", "1.99.99") > 0)
        assertTrue(AppUpdateManager.compareSemver("1.0.0", "1.0.0-beta.1") > 0)
        assertTrue(AppUpdateManager.compareSemver("1.0.0-beta.2", "1.0.0-beta.1") > 0)
        assertTrue(AppUpdateManager.compareSemver("1.0.0-rc.1", "1.0.0-beta.9") > 0)
        assertEquals(0, AppUpdateManager.compareSemver("1.0.0", "v1.0.0"))
        assertEquals(0, AppUpdateManager.compareSemver("v1.2.3+build45", "1.2.3"))
        assertTrue(AppUpdateManager.compareSemver("1.0.0", "v1.0.1") < 0)
    }

    @Test
    fun selectsBestApkAssetForDeviceAbiOrUniversal() {
        val assets = listOf(
            AppUpdateManager.ReleaseAsset("CraftGlass-v1.1.0-armeabi-v7a.apk", "https://example.com/arm32.apk", 100),
            AppUpdateManager.ReleaseAsset("CraftGlass-v1.1.0-arm64-v8a.apk", "https://example.com/arm64.apk", 120),
            AppUpdateManager.ReleaseAsset("CraftGlass-v1.1.0-x86_64.apk", "https://example.com/x64.apk", 130),
            AppUpdateManager.ReleaseAsset("CraftGlass-v1.1.0-universal.apk", "https://example.com/uni.apk", 200),
        )

        assertEquals(
            "CraftGlass-v1.1.0-arm64-v8a.apk",
            AppUpdateManager.selectBestApkAsset(assets, listOf("arm64-v8a", "armeabi-v7a"))?.name,
        )
        assertEquals(
            "CraftGlass-v1.1.0-x86_64.apk",
            AppUpdateManager.selectBestApkAsset(assets, listOf("x86_64", "x86"))?.name,
        )
        assertEquals(
            "CraftGlass-v1.1.0-universal.apk",
            AppUpdateManager.selectBestApkAsset(assets, listOf("x86"))?.name,
        )

        val singleUniversal = listOf(
            AppUpdateManager.ReleaseAsset("CraftGlass-MCServer-v1.1.0.apk", "https://example.com/app.apk", 500),
            AppUpdateManager.ReleaseAsset("CraftGlass-MCServer-v1.1.0.apk.sha256", "https://example.com/app.sha256", 90),
        )
        assertEquals(
            "CraftGlass-MCServer-v1.1.0.apk",
            AppUpdateManager.selectBestApkAsset(singleUniversal, listOf("arm64-v8a"))?.name,
        )
    }

    @Test
    fun mirrorCandidatesApplyCustomAndChinaProxiesForGithubUrls() {
        val ghUrl = "https://github.com/FYou87/craftglass-mc-server/releases/download/v1.0.1/CraftGlass-MCServer-v1.0.1.apk"
        val mirrored = JreDownloadSpec.buildMirrorCandidates(
            targetUrl = ghUrl,
            useChinaMirror = true,
            customMirrorUrl = "https://my-mirror.example.com",
        )
        assertEquals("https://my-mirror.example.com/$ghUrl", mirrored[0])
        assertEquals("https://gh-proxy.com/$ghUrl", mirrored[1])
        assertEquals("https://ghproxy.net/$ghUrl", mirrored[2])
        assertEquals("https://ghfast.top/$ghUrl", mirrored[3])
        assertEquals(ghUrl, mirrored.last())

        val directOnly = JreDownloadSpec.buildMirrorCandidates(
            targetUrl = ghUrl,
            useChinaMirror = false,
        )
        assertEquals(listOf(ghUrl), directOnly)
    }

    @Test
    fun checkForUpdatesParsesGithubLatestReleaseAndCompanionSha256() = runTest {
        val apkUrl = server.url("/downloads/CraftGlass-MCServer-v1.0.1.apk").toString()
        val shaUrl = server.url("/downloads/CraftGlass-MCServer-v1.0.1.apk.sha256").toString()
        val expectedSha = "a".repeat(64)

        val releaseJson = """
            {
              "tag_name": "v1.0.1",
              "name": "CraftGlass v1.0.1",
              "body": "### 更新内容\n- 新增应用内自动更新",
              "published_at": "2026-12-30T14:50:00Z",
              "html_url": "https://github.com/FYou87/craftglass-mc-server/releases/tag/v1.0.1",
              "prerelease": false,
              "draft": false,
              "assets": [
                {
                  "name": "CraftGlass-MCServer-v1.0.1.apk",
                  "size": 6700000,
                  "browser_download_url": "$apkUrl"
                },
                {
                  "name": "CraftGlass-MCServer-v1.0.1.apk.sha256",
                  "size": 98,
                  "browser_download_url": "$shaUrl"
                }
              ]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(releaseJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody("$expectedSha  CraftGlass-MCServer-v1.0.1.apk\n"))

        val prefs = InMemoryUpdatePrefsStore()
        val manager = AppUpdateManager(
            cacheDir = tempFolder.root,
            prefsStore = prefs,
            httpClient = client,
            repoOwner = "FYou87",
            repoName = "craftglass-mc-server",
            currentVersionName = "1.0.0",
            apiBaseUrl = server.url("").toString().trimEnd('/'),
        )

        val state = manager.checkForUpdates(manual = true, useMirror = false)
        assertTrue("Expected UpdateAvailable, got $state", state is UpdateCheckState.UpdateAvailable)
        val info = (state as UpdateCheckState.UpdateAvailable).info
        assertEquals("v1.0.1", info.tagName)
        assertEquals("1.0.1", info.versionName)
        assertEquals(apkUrl, info.apkDownloadUrl)
        assertEquals(expectedSha, info.apkSha256)
        assertFalse(info.isPrerelease)

        // Ignoring this version suppresses automatic checks but manual check can still surface it
        manager.ignoreVersion("v1.0.1")
        assertTrue(manager.isVersionIgnored("v1.0.1"))
        assertTrue(manager.checkState.value is UpdateCheckState.UpToDate)
    }

    @Test
    fun checkForUpdatesHandles404AndZeroReleasesGracefullyAsUpToDate() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val manager = AppUpdateManager(
            cacheDir = tempFolder.root,
            httpClient = client,
            repoOwner = "FYou87",
            repoName = "craftglass-mc-server",
            currentVersionName = "1.0.0",
            apiBaseUrl = server.url("").toString().trimEnd('/'),
        )

        val state = manager.checkForUpdates(manual = true, useMirror = false)
        assertTrue("Expected UpToDate when 0 releases exist, got $state", state is UpdateCheckState.UpToDate)
        val upToDate = state as UpdateCheckState.UpToDate
        assertEquals("1.0.0", upToDate.currentVersion)
        assertNull(upToDate.latestTag)
    }

    @Test
    fun checkForUpdatesRespectsSixHourThrottleForSilentChecks() = runTest {
        var fakeClock = 1_000_000L
        val prefs = InMemoryUpdatePrefsStore()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        val manager = AppUpdateManager(
            cacheDir = tempFolder.root,
            prefsStore = prefs,
            httpClient = client,
            repoOwner = "FYou87",
            repoName = "craftglass-mc-server",
            currentVersionName = "1.0.0",
            apiBaseUrl = server.url("").toString().trimEnd('/'),
            supportedAbisProvider = { listOf("arm64-v8a") },
            clockMs = { fakeClock },
        )

        val first = manager.checkForUpdates(manual = false, useMirror = false)
        assertTrue(first is UpdateCheckState.UpToDate)
        assertEquals(2, server.requestCount)

        // 1 hour later: silent check should skip network completely
        fakeClock += 60 * 60 * 1000L
        val throttled = manager.checkForUpdates(manual = false, useMirror = false)
        assertTrue(throttled is UpdateCheckState.UpToDate)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun downloadUpdateVerifiesSha256AndTransitionsToReadyToInstall() = runTest {
        val fakeApkFile = File(tempFolder.root, "source.apk")
        ZipOutputStream(fakeApkFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("craftglass-apk-payload".toByteArray())
            zos.closeEntry()
        }
        val apkBytes = fakeApkFile.readBytes()
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(apkBytes)
            .joinToString("") { "%02x".format(it) }

        val downloadUrl = server.url("/CraftGlass-MCServer-v1.0.2.apk").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(apkBytes))
                .addHeader("Content-Length", apkBytes.size)
        )

        val cacheRoot = File(tempFolder.root, "app-cache").apply { mkdirs() }
        // Plant an old stale APK to confirm cleanup runs
        val staleApk = File(cacheRoot, "updates/CraftGlass-MCServer-v1.0.0.apk").apply {
            parentFile?.mkdirs()
            writeText("old")
        }

        val manager = AppUpdateManager(
            cacheDir = cacheRoot,
            httpClient = client,
            repoOwner = "FYou87",
            repoName = "craftglass-mc-server",
            currentVersionName = "1.0.0",
            apiBaseUrl = server.url("").toString().trimEnd('/'),
        )

        val info = AppUpdateInfo(
            tagName = "v1.0.2",
            versionName = "1.0.2",
            releaseTitle = "v1.0.2",
            releaseNotes = "Bug fixes",
            publishedAt = "2026-12-30T15:00:00Z",
            htmlUrl = "https://github.com/FYou87/craftglass-mc-server/releases/tag/v1.0.2",
            apkDownloadUrl = downloadUrl,
            apkFileName = "CraftGlass-MCServer-v1.0.2.apk",
            apkSizeBytes = apkBytes.size.toLong(),
            apkSha256 = expectedSha256,
        )

        val result = manager.downloadUpdate(info, useMirror = false)
        assertTrue("Expected download success, got $result", result.isSuccess)
        val downloaded = result.getOrThrow()
        assertTrue(downloaded.isFile)
        assertEquals(expectedSha256, HttpHelper.computeHash(downloaded, "SHA-256"))
        assertFalse("Stale APK should be cleaned up", staleApk.exists())

        val dlState = manager.downloadState.value
        assertTrue("Expected ReadyToInstall, got $dlState", dlState is UpdateDownloadState.ReadyToInstall)
        assertEquals(downloaded.absolutePath, (dlState as UpdateDownloadState.ReadyToInstall).apkPath)
    }

    @Test
    fun downloadUpdateRejectsSha256Mismatch() = runTest {
        val downloadUrl = server.url("/bad.apk").toString()
        repeat(4) {
            server.enqueue(MockResponse().setResponseCode(200).setBody("corrupted-bytes"))
        }

        val manager = AppUpdateManager(
            cacheDir = File(tempFolder.root, "bad-cache").apply { mkdirs() },
            httpClient = client,
            repoOwner = "FYou87",
            repoName = "craftglass-mc-server",
            currentVersionName = "1.0.0",
            apiBaseUrl = server.url("").toString().trimEnd('/'),
        )
        val info = AppUpdateInfo(
            tagName = "v1.0.3",
            versionName = "1.0.3",
            releaseTitle = "v1.0.3",
            releaseNotes = "",
            publishedAt = "",
            htmlUrl = "",
            apkDownloadUrl = downloadUrl,
            apkFileName = "bad.apk",
            apkSha256 = "0".repeat(64),
        )

        val result = manager.downloadUpdate(info, useMirror = false)
        assertTrue(result.isFailure)
        assertTrue(manager.downloadState.value is UpdateDownloadState.Failed)
    }
}
