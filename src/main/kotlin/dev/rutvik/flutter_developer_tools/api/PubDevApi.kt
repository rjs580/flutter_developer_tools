package dev.rutvik.flutter_developer_tools.api

import com.google.gson.JsonParser
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.InlayHintsPassFactoryInternal
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.ProjectManager
import com.intellij.psi.PsiManager
import com.intellij.util.io.HttpRequests
import dev.rutvik.flutter_developer_tools.models.PubPackage
import dev.rutvik.flutter_developer_tools.services.PubPackageCacheService
import dev.rutvik.flutter_developer_tools.utils.awaitCancellably
import kotlinx.coroutines.*
import kotlinx.coroutines.future.asCompletableFuture
import org.jetbrains.annotations.TestOnly
import org.jetbrains.annotations.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean


/**
 * API client for interacting with pub.dev package repository.
 * Provides functionality to fetch package names and details from pub.dev,
 * with caching support to minimize network requests.
 * All network operations are performed asynchronously on background threads
 * with callbacks executed on the EDT.
 */
object PubDevApi {
    private val log = Logger.getInstance(PubDevApi::class.java)

    // Both HTTP requests use 5s connect / 10s read timeouts, so a healthy fetch finishes well within this.
    private const val PACKAGE_INFO_TIMEOUT_MS = 15_000L

    // Callers ask on every highlighting pass, so back off after a failure (offline, private package).
    private const val RETRY_DELAY_MS = 60_000L
    private val lastFailures = ConcurrentHashMap<String, Long>()

    @Volatile
    private var namesFailedAt = 0L
    private val fetchingNames = AtomicBoolean(false)

    // Coroutine scope for managing background operations
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Reads a pub.dev URL as text. Replaceable so tests can run without the network. */
    @Volatile
    @VisibleForTesting
    internal var fetchText: (String) -> String = { url ->
        HttpRequests.request(url)
            .connectTimeout(5000)
            .readTimeout(10000)
            .connect { it.readString() }
    }

    // Track in-flight requests to prevent duplicate fetches
    private val inFlightRequests = ConcurrentHashMap<String, Deferred<PubPackage?>>()

    /**
     * Refreshes the package name list in the background when it is missing or past its TTL.
     * Safe to call on every completion: one fetch runs at a time, and a failed one is not retried right away.
     */
    fun requestPackageNamesIfNeeded() {
        val cache = PubPackageCacheService.getInstance()
        if (!cache.shouldRefetchPackageNames()) return
        if (System.currentTimeMillis() - namesFailedAt < RETRY_DELAY_MS) return
        if (!fetchingNames.compareAndSet(false, true)) return

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val json = fetchText("https://pub.dev/api/package-name-completion-data")
                val names = JsonParser.parseString(json).asJsonObject["packages"].asJsonArray.map { it.asString }

                cache.addPackageNames(names)
                cache.updatePackageListTimestamp()
            } catch (e: Exception) {
                namesFailedAt = System.currentTimeMillis()
                log.warn("Failed to fetch package names", e)
            } finally {
                fetchingNames.set(false)
            }
        }
    }

    /** Forgets recent failures, so one test's fake outage does not hold back the next test. */
    @TestOnly
    internal fun forgetFailures() {
        lastFailures.clear()
        namesFailedAt = 0L
    }

    fun waitForPackageInfo(name: String): PubPackage? {
        val cache = PubPackageCacheService.getInstance()
        val cachedInfo = cache.getInfo(name)

        if (cachedInfo?.latestVersion != null) {
            // Show what we have now; a stale entry is refreshed in the background for next time.
            requestDetailsIfNeeded(name)
            return cachedInfo
        }

        // Callers hold a read action (documentation popup), so complete straight from the IO coroutine on
        // success and failure alike, rather than via an EDT callback, and stay cancellable while waiting.
        val future = scope.async { detailsRequest(name).await() }.asCompletableFuture()
        val info = awaitCancellably(future, PACKAGE_INFO_TIMEOUT_MS) ?: return cache.getInfo(name)

        ApplicationManager.getApplication().invokeLater { cache.updateDetails(info) }
        return info
    }

    /**
     * Refreshes the cached details of [name] in the background when they are missing or past their TTL.
     * Safe to call from every highlighting pass: callers keep showing the cached value meanwhile.
     */
    fun requestDetailsIfNeeded(name: String) {
        val cache = PubPackageCacheService.getInstance()
        if (cache.getInfo(name)?.latestVersion != null && !cache.shouldRefetchDetails(name)) return

        val failedAt = lastFailures[name]
        if (failedAt != null && System.currentTimeMillis() - failedAt < RETRY_DELAY_MS) return

        fetchDetails(name)
    }

    private fun fetchDetails(name: String) {
        val request = detailsRequest(name)

        // Launch coroutine to handle result
        scope.launch {
            try {
                val result = request.await() ?: return@launch
                ApplicationManager.getApplication().invokeLater {
                    val cache = PubPackageCacheService.getInstance()
                    val changed = cache.getInfo(name) != result
                    cache.updateDetails(result)
                    if (changed) refreshOpenPubspecs()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Failed to fetch details for $name", e)
            }
        }
    }

    /** Redraws hints and warnings in open pubspec.yaml editors. Must run on the EDT. */
    private fun refreshOpenPubspecs() {
        for (project in ProjectManager.getInstance().openProjects) {
            if (project.isDisposed) continue
            val editors = FileEditorManager.getInstance(project)
            for (file in editors.openFiles.filter { it.name == "pubspec.yaml" }) {
                // The inlay pass is skipped while the PSI is unchanged, so a daemon restart alone is not enough.
                editors.getAllEditors(file).filterIsInstance<TextEditor>()
                    .forEach { InlayHintsPassFactoryInternal.clearModificationStamp(it.editor) }
                PsiManager.getInstance(project).findFile(file)
                    ?.let { DaemonCodeAnalyzer.getInstance(project).restart(it) }
            }
        }
    }

    /**
     * Returns the in-flight details request for [name], starting one if none is active.
     * Synchronized because hints and warnings ask for the same package from different threads.
     */
    @Synchronized
    private fun detailsRequest(name: String): Deferred<PubPackage?> {
        // Attach to an in-flight request instead of fetching twice
        val existingRequest = inFlightRequests[name]
        if (existingRequest != null && existingRequest.isActive) {
            return existingRequest
        }

        // Create new deferred request
        val deferred = scope.async {
            try {
                val detailsDeferred = async {
                    try {
                        fetchText("https://pub.dev/api/packages/$name")
                    } catch (e: Exception) {
                        log.warn("Failed to fetch package details for $name", e)
                        null
                    }
                }

                val scoreDeferred = async {
                    try {
                        fetchText("https://pub.dev/api/packages/$name/score")
                    } catch (e: Exception) {
                        log.warn("Failed to fetch package score for $name", e)
                        null
                    }
                }

                val details = detailsDeferred.await()
                val score = scoreDeferred.await()

                // If either request failed, don't proceed
                if (details == null || score == null) {
                    lastFailures[name] = System.currentTimeMillis()
                    return@async null
                }

                val jsonDetails = JsonParser.parseString(details).asJsonObject
                val latestDetails = jsonDetails["latest"].asJsonObject
                val latestVersion = latestDetails["version"].asString
                val pubspecObj = latestDetails["pubspec"].asJsonObject
                val description = pubspecObj["description"]?.asString
                val repositoryUrl = pubspecObj["repository"]?.asString
                val homepageUrl = pubspecObj["homepage"]?.asString
                val versions = jsonDetails.getAsJsonArray("versions")
                    ?.map { it.asJsonObject["version"].asString }
                    ?.toList()

                val jsonScore = JsonParser.parseString(score).asJsonObject
                val likes = jsonScore["likeCount"]?.asInt ?: 0
                val pubPoints = jsonScore["grantedPoints"]?.asInt ?: 0

                val tags = jsonScore.getAsJsonArray("tags")?.map { it.asString }

                PubPackage(
                    name,
                    latestVersion,
                    versions,
                    description,
                    likes,
                    pubPoints,
                    tags,
                    repositoryUrl,
                    homepageUrl,
                )
            } catch (e: Exception) {
                log.warn("Failed to fetch details for $name", e)
                lastFailures[name] = System.currentTimeMillis()
                null
            } finally {
                // Clean up in-flight request
                inFlightRequests.remove(name)
            }
        }

        inFlightRequests[name] = deferred
        return deferred
    }
}