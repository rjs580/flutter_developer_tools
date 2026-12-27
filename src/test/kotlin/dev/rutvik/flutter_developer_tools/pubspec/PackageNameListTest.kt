package dev.rutvik.flutter_developer_tools.pubspec

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.rutvik.flutter_developer_tools.api.PubDevApi
import dev.rutvik.flutter_developer_tools.models.PackageCacheState
import dev.rutvik.flutter_developer_tools.models.PubPackage
import dev.rutvik.flutter_developer_tools.services.PubPackageCacheService
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** The package name list must refresh from completion, not only when the IDE starts. pub.dev is faked. */
class PackageNameListTest : BasePlatformTestCase() {

    private val cache get() = PubPackageCacheService.getInstance()
    private val listRequests = AtomicInteger()
    private val realFetchText = PubDevApi.fetchText

    override fun setUp() {
        super.setUp()
        PubDevApi.forgetFailures()
        fakePubDev { """{"packages": ["old_pkg", "new_pkg"]}""" }
    }

    override fun tearDown() {
        try {
            PubDevApi.fetchText = realFetchText
            PubDevApi.forgetFailures()
            cache.clearAll()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testCompletionRefreshesStaleList() {
        cacheList(updatedAt = Instant.now().epochSecond - 9 * HOUR)

        completeInPubspec()

        PlatformTestUtil.waitWithEventsDispatching("list was never refreshed", { cache.getInfo("new_pkg") != null }, 5)
        PlatformTestUtil.waitWithEventsDispatching("list is still stale", { !cache.shouldRefetchPackageNames() }, 5)
    }

    fun testCompletionFetchesListThatNeverLoaded() {
        cache.loadState(PackageCacheState())

        completeInPubspec()

        PlatformTestUtil.waitWithEventsDispatching("list was never fetched", { cache.getInfo("new_pkg") != null }, 5)
    }

    fun testFreshListIsNotFetched() {
        cacheList(updatedAt = Instant.now().epochSecond - HOUR)

        completeInPubspec()
        settle()

        assertEquals(0, listRequests.get())
    }

    fun testFailedListFetchIsNotRetriedOnEveryCompletion() {
        fakePubDev { throw IOException("offline") }
        cacheList(updatedAt = Instant.now().epochSecond - 9 * HOUR)

        repeat(3) {
            completeInPubspec()
            settle()
        }

        assertEquals(1, listRequests.get())
        assertTrue("a failure must not count as an update", cache.shouldRefetchPackageNames())
    }

    private fun fakePubDev(listAnswer: () -> String) {
        PubDevApi.fetchText = { url ->
            if (!url.endsWith("/package-name-completion-data")) throw IOException("details are not part of this test")
            listRequests.incrementAndGet()
            listAnswer()
        }
    }

    private fun cacheList(updatedAt: Long) =
        cache.loadState(PackageCacheState(packages = listOf(PubPackage("old_pkg")), lastPackageListUpdate = updatedAt))

    private fun completeInPubspec() {
        myFixture.configureByText("pubspec.yaml", "name: app\ndependencies:\n  zz<caret>\n")
        myFixture.completeBasic()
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
        const val HOUR = 3_600L
    }
}
