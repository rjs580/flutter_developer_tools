package dev.rutvik.flutter_developer_tools.buildRunner

import com.intellij.execution.process.NopProcessHandler
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorNotificationProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Function
import javax.swing.JComponent

/** The build_runner banner must be redrawn when watch ends without anyone clicking "Stop Watch". */
class WatchBannerTest : BasePlatformTestCase() {

    fun testBannerIsRefreshedWhenWatchEndsByItself() {
        // Records whether watch was running each time the IDE redraws the banners.
        val seen = CopyOnWriteArrayList<Boolean>()
        val probe = object : EditorNotificationProvider {
            override fun collectNotificationData(
                project: Project,
                file: VirtualFile
            ): Function<in FileEditor, out JComponent?>? {
                seen.add(BuildRunnerCommands.isWatchRunning())
                return null
            }
        }
        myFixture.configureByText("a.txt", "")
        val watch = NopProcessHandler()
        BuildRunnerCommands.trackWatch(watch)
        watch.startNotify()
        assertTrue(BuildRunnerCommands.isWatchRunning())

        EditorNotificationProvider.EP_NAME.getPoint(project).registerExtension(probe, testRootDisposable)
        PlatformTestUtil.waitWithEventsDispatching("banner was never drawn", { seen.contains(true) }, 5)

        watch.destroyProcess()

        PlatformTestUtil.waitWithEventsDispatching("banner still shows a running watch", { seen.last() == false }, 5)
        assertFalse(BuildRunnerCommands.isWatchRunning())
    }
}
