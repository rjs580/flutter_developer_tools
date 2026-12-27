package dev.rutvik.flutter_developer_tools.pubspec

import com.intellij.codeInsight.hints.InlayHintsSettings
import com.intellij.codeInsight.hints.SettingsKey
import com.intellij.codeInsight.hints.NoSettings
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.rutvik.flutter_developer_tools.api.PubDevApi
import dev.rutvik.flutter_developer_tools.models.PackageCacheState
import dev.rutvik.flutter_developer_tools.models.PubPackage
import dev.rutvik.flutter_developer_tools.services.PubPackageCacheService
import org.jetbrains.yaml.YAMLLanguage
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for #3: cached package details past their TTL were never fetched again.
 *
 * pub.dev is faked. Each test uses its own package name, because [PubDevApi] remembers failures and in-flight
 * requests for the whole IDE session.
 */
class StalePackageDetailsTest : BasePlatformTestCase() {

    private val cache get() = PubPackageCacheService.getInstance()
    private val requests = ConcurrentLinkedQueue<String>()
    /** Holds pub.dev's answer back until the first highlighting pass is over, as a real network would. */
    private val networkAnswers = CountDownLatch(1)
    private val realFetchText = PubDevApi.fetchText
    private val hintsKey = SettingsKey<NoSettings>("pubspec.version.hints")

    override fun setUp() {
        super.setUp()
        PubDevApi.fetchText = { url ->
            requests.add(url)
            networkAnswers.await(5, TimeUnit.SECONDS)
            if (url.endsWith("/score")) {
                """{"likeCount": 1, "grantedPoints": 160, "tags": []}"""
            } else {
                """{"latest": {"version": "1.7.0", "pubspec": {}}, "versions": [{"version": "1.6.0"}, {"version": "1.7.0"}]}"""
            }
        }
    }

    override fun tearDown() {
        try {
            networkAnswers.countDown()
            PubDevApi.fetchText = realFetchText
            InlayHintsSettings.instance().changeHintTypeStatus(hintsKey, YAMLLanguage.INSTANCE, true)
            cache.clearAll()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testStaleEntryUpdatesHintAndWarningWithoutAnEdit() {
        cachePackage("stale_pkg", ageSeconds = 90 * DAY)
        openPubspec("stale_pkg")
        assertEquals("nothing newer is known yet", 0 to 0, warningsAndHints())

        waitForLatest("stale_pkg", "1.7.0")

        assertEquals("warning and hint after the refresh", 1 to 1, warningsAndHints())
        assertEquals("hint and warning share one fetch", 2, requests.size)
    }

    fun testWarningRefreshesStaleEntryWhenHintsAreTurnedOff() {
        InlayHintsSettings.instance().changeHintTypeStatus(hintsKey, YAMLLanguage.INSTANCE, false)
        cachePackage("warning_only_pkg", ageSeconds = 90 * DAY)
        openPubspec("warning_only_pkg")
        warningsAndHints()

        waitForLatest("warning_only_pkg", "1.7.0")

        assertEquals(1 to 0, warningsAndHints())
    }

    fun testHoverShowsCachedInfoThenRefreshesIt() {
        cachePackage("hover_pkg", ageSeconds = 90 * DAY)

        assertEquals("hover must not wait for the network", "1.6.0", PubDevApi.waitForPackageInfo("hover_pkg")?.latestVersion)

        waitForLatest("hover_pkg", "1.7.0")
    }

    fun testFreshEntryIsNotFetched() {
        cachePackage("fresh_pkg", ageSeconds = 0)
        openPubspec("fresh_pkg")

        warningsAndHints()
        settle()

        assertEmpty(requests)
    }

    fun testFailedFetchIsNotRetriedOnEveryPass() {
        PubDevApi.fetchText = { url -> requests.add(url); throw IOException("offline") }
        cachePackage("offline_pkg", ageSeconds = 90 * DAY)
        openPubspec("offline_pkg")

        repeat(4) {
            myFixture.type(" ")
            warningsAndHints()
            settle()
        }

        assertEquals("one details request and one score request", 2, requests.size)
        assertEquals("the old value is kept", "1.6.0", cache.getInfo("offline_pkg")?.latestVersion)
    }

    private fun cachePackage(name: String, ageSeconds: Long) {
        cache.loadState(
            PackageCacheState(
                packages = listOf(PubPackage(name, latestVersion = "1.6.0", versions = listOf("1.6.0"))),
                lastPackageListUpdate = 1L,
                packageDetailsTimestamps = mutableMapOf(name to Instant.now().epochSecond - ageSeconds)
            )
        )
    }

    private fun openPubspec(name: String) {
        myFixture.configureByText("pubspec.yaml", "name: app\ndependencies:\n  $name: ^1.6.0\n")
    }

    /** Runs one highlighting pass, then counts the update warnings and the inlay hints in the editor. */
    private fun warningsAndHints(): Pair<Int, Int> {
        val warnings = myFixture.doHighlighting().count { it.description?.startsWith("Update available") == true }
        val hints = myFixture.editor.inlayModel.getInlineElementsInRange(0, myFixture.editor.document.textLength).size
        return warnings to hints
    }

    private fun waitForLatest(name: String, version: String) {
        networkAnswers.countDown()
        PlatformTestUtil.waitWithEventsDispatching(
            "$name was never refreshed to $version",
            { cache.getInfo(name)?.latestVersion == version },
            5
        )
    }

    /** Gives background requests time to start and finish. */
    private fun settle() {
        val end = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < end) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private companion object {
        const val DAY = 86_400L
    }
}
