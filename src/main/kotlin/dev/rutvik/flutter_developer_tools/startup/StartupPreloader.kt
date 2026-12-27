package dev.rutvik.flutter_developer_tools.startup

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationManager
import dev.rutvik.flutter_developer_tools.api.PubDevApi

/**
 * Preloads the pub.dev package name list when the IDE frame is created, if it is missing or out of date.
 * Completion makes the same check later, so an IDE that started offline or stays open for days catches up.
 *
 * Runs on a background thread, because loading the cache reads a large file.
 */
class StartupPreloader : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        ApplicationManager.getApplication().executeOnPooledThread {
            PubDevApi.requestPackageNamesIfNeeded()
        }
    }
}
