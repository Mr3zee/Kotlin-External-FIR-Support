@file:Suppress("RemoveUnnecessaryParentheses")

package com.github.mr3zee.kefs

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros.WORKSPACE_FILE
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NlsContexts
import com.intellij.util.io.createDirectories
import com.intellij.util.messages.Topic
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.*
import kotlin.time.Duration.Companion.minutes

internal sealed interface ArtifactStatus {
    data class Success(
        val requestedVersion: RequestedVersion,
        // intentionally the only place where resolved plays a part in equality check
        //  because and is used to update the status in UI
        val resolvedVersion: ResolvedVersion,
        val criteria: KotlinPluginDescriptor.VersionMatching,
    ) : ArtifactStatus

    object PartialSuccess : ArtifactStatus

    object InProgress : ArtifactStatus
    data class FailedToFetch(
        @NlsContexts.Label val shortMessage: String,
    ) : ArtifactStatus

    data class ExceptionInRuntime(
        val jarId: JarId,
    ) : ArtifactStatus

    object Disabled : ArtifactStatus
    object Skipped : ArtifactStatus
}

internal sealed interface ArtifactState {
    class Cached(
        val jar: Jar,
        val requestedVersion: RequestedVersion,
        val resolvedVersion: ResolvedVersion,
        val criteria: KotlinPluginDescriptor.VersionMatching,
        val origin: KotlinArtifactsRepository,
    ) : ArtifactState

    class FailedToFetch(
        val message: String,
    ) : ArtifactState

    class NotFound(
        val message: String,
    ) : ArtifactState

    object FoundButBundleIsIncomplete : ArtifactState
}

private fun ArtifactState.toStatus(): ArtifactStatus {
    return when (this) {
        is ArtifactState.Cached -> ArtifactStatus.Success(requestedVersion, resolvedVersion, criteria)
        is ArtifactState.FoundButBundleIsIncomplete -> ArtifactStatus.PartialSuccess
        is ArtifactState.FailedToFetch -> ArtifactStatus.FailedToFetch(
            KefsBundle.message("status.failedToFetch")
        )

        is ArtifactState.NotFound -> ArtifactStatus.FailedToFetch(
            KefsBundle.message("status.notFound")
        )
    }
}

internal sealed interface DevKitLookup {
    object NotDevKit : DevKitLookup

    // null path means the jar can't be loaded (or the plugin is disabled)
    class Found(val path: Path?) : DevKitLookup
}

private sealed interface DevKitLoad {
    /**
     * [path] is what is provided to the IDE for the jar now, null if there is nothing to provide.
     * [changed] is true if it is not what was provided before the load.
     */
    class Done(val path: Path?, val changed: Boolean) : DevKitLoad

    class NotDevKit(val changed: Boolean) : DevKitLoad

    // the jar can't be read yet, what is already provided for it is not changed
    object Incomplete : DevKitLoad

    // the load can't be done right now, for example, the jar is being replaced
    object Retry : DevKitLoad
}

internal interface KotlinPluginStatusUpdater {
    fun updatePlugin(pluginName: String, status: ArtifactStatus)
    fun updateArtifact(pluginName: String, mavenId: String, status: ArtifactStatus)
    fun updateVersion(pluginName: String, mavenId: String, requestedVersion: RequestedVersion, status: ArtifactStatus)

    fun reset()
    fun redraw()

    companion object {
        @Topic.ProjectLevel
        val TOPIC = Topic("Kotlin Plugins Status Change", KotlinPluginStatusUpdater::class.java)
    }
}

internal class KotlinVersionMismatch(
    val ideVersion: String,
    val jarVersion: String,
) {
    override fun toString(): String {
        return "Used version: $jarVersion, expected version: $ideVersion"
    }
}

internal interface KotlinPluginDiscoveryUpdater {
    suspend fun discoveredSync(discovery: Discovery, redrawAfterUpdate: Boolean)

    /**
     * Same as [discoveredSync], for the callers that can't suspend.
     */
    fun discoveredBlocking(discovery: Discovery, redrawAfterUpdate: Boolean)

    class Discovery(
        val pluginName: String,
        val mavenId: String,
        val requestedVersion: RequestedVersion,
        val resolvedVersion: ResolvedVersion,
        val origin: KotlinArtifactsRepository,
        val jar: Path,
        val checksum: String,
        val isLocal: Boolean,
        val kotlinVersionMismatch: KotlinVersionMismatch?,
    ) {
        val jarId = JarId(pluginName, mavenId, requestedVersion, resolvedVersion)
    }
}

internal suspend fun KotlinPluginDiscoveryUpdater.discoveredSync(
    pluginName: String,
    mavenId: String,
    requestedVersion: RequestedVersion,
    resolvedVersion: ResolvedVersion,
    origin: KotlinArtifactsRepository,
    jar: Path,
    checksum: String,
    isLocal: Boolean,
    kotlinVersionMismatch: KotlinVersionMismatch?,
) {
    discoveredSync(
        KotlinPluginDiscoveryUpdater.Discovery(
            pluginName = pluginName,
            mavenId = mavenId,
            requestedVersion = requestedVersion,
            resolvedVersion = resolvedVersion,
            origin = origin,
            jar = jar,
            checksum = checksum,
            isLocal = isLocal,
            kotlinVersionMismatch = kotlinVersionMismatch,
        ),
        redrawAfterUpdate = true,
    )
}

internal class KefsStorageState : BaseState() {
    var autoUpdate by property(true)
    var updateInterval by property(20)
    var extendedInvalidationDebounce by property(false)
}

@Service(Service.Level.PROJECT)
@State(
    name = "com.github.mr3zee.kotlinPlugins.KotlinPluginsStorageState",
    storages = [Storage(WORKSPACE_FILE)],
)
internal class KefsStorage(
    private val project: Project,
    parentScope: CoroutineScope,
) : SimplePersistentStateComponent<KefsStorageState>(KefsStorageState()) {
    fun updateState(autoUpdate: Boolean, updateInterval: Int) {
        val oldAutoUpdate = state.autoUpdate
        val oldUpdateInterval = state.updateInterval

        state.autoUpdate = autoUpdate

        if (updateInterval > 0) {
            state.updateInterval = updateInterval
        } else {
            state.updateInterval = 20
        }

        if (oldAutoUpdate != autoUpdate || oldUpdateInterval != updateInterval) {
            resetAutoupdates()
        }
    }

    @Volatile
    private var cacheDirPath: Path? = null
    private val scope = parentScope + SupervisorJob(parentScope.coroutineContext.job)

    internal val fileWatcher = KefsFileWatcher(object : FileWatcherCallback {
        override fun onLocalRepoChange(repoRoot: Path) {
            handleLocalRepoChange(repoRoot)
        }

        override fun onCacheDirExternalChange() {
            clearState()
        }

        override fun onDevKitDirChange(dir: Path) {
            logger.debug("File watcher detected changes in dev kit dir: $dir")
            recheckDevKitJars(dir)
        }
    })

    suspend fun cacheDir(): Path? {
        return cacheDirPath ?: project.service<KefsCacheDirService>().get().also { cacheDirPath = it }
    }

    private val actualizerLock = Mutex()
    private val actualizerJobs = ConcurrentHashMap<VersionedKotlinPluginDescriptor, Job>()

    private val indexLock = Mutex()
    private val indexJobs = ConcurrentHashMap<VersionedKotlinPluginDescriptor, Job>()

    private val logger by lazy { thisLogger() }

    private val pluginsCache = ConcurrentHashMap<String, ConcurrentHashMap<RequestedPluginKey, ArtifactState>>()

    private val lifecycleCache = ConcurrentHashMap<Pair<String, RequestedVersion>, Map<String, Path>>()

    private class DevKitSource(
        val pluginName: String,
        val key: RequestedPluginKey,
        val stamp: FileStamp,
    )

    // source jar -> what was loaded from it, the state itself is stored in pluginsCache
    private val devKitSources = ConcurrentHashMap<Path, DevKitSource>()
    private val devKitDetections = ConcurrentHashMap<Path, Pair<FileStamp, DevKitDetection>>()
    private val devKitJobs = ConcurrentHashMap<Path, Job>()

    // sources requested to be loaded while their job was already running
    private val devKitReloads = ConcurrentHashMap.newKeySet<Path>()

    // Jars that the IDE requested and got no path for. The IDE requests a jar again only after
    // its plugin caches are invalidated, so they are invalidated once such a jar is loaded.
    private val devKitPending = ConcurrentHashMap.newKeySet<Path>()

    // Jars are loaded one at a time, the names of the loaded ones affect the names of the others.
    // A thread lock: a provider call loads a jar without a coroutine.
    private val devKitLoadLock = ReentrantLock()

    private val lastProvideCallTimestamp = AtomicLong(0)
    private val providerCallInProgress = AtomicLong(0L)
    private val invalidationJob = AtomicReference<Job?>(null)

    companion object {
        const val KEFS_STORAGE_DIRECTORY = ".kefs"

        private const val INVALIDATION_DEBOUNCE_BASE_MS = 750L
        private const val INVALIDATION_DEBOUNCE_EXTENDED_MS = 2000L

        private const val DEVKIT_STABILITY_DELAY_MS = 300L
        private const val DEVKIT_STABILITY_ATTEMPTS = 20
        private const val DEVKIT_COPY_ATTEMPTS = 3
    }

    private val invalidationDebounceMs: Long
        get() = if (state.extendedInvalidationDebounce) INVALIDATION_DEBOUNCE_EXTENDED_MS else INVALIDATION_DEBOUNCE_BASE_MS

    private val statusPublisher by lazy {
        project.messageBus.syncPublisher(KotlinPluginStatusUpdater.TOPIC)
    }

    private val discoveryPublisher: KotlinPluginDiscoveryUpdater
        get() {
            return project.service<KefsExceptionReporter>()
        }

    private val fileWatcherThread by lazy {
        Executors.newSingleThreadExecutor()
    }

    private suspend inline fun internalClearStateNoInvalidate(and: () -> Unit = {}) {
        try {
            while (true) {
                actualizerJobs.values.forEach { it.cancelAndJoin() }
                if (actualizerLock.tryLock()) {
                    break
                }
            }

            while (true) {
                indexJobs.values.forEach { it.cancelAndJoin() }
                if (indexLock.tryLock()) {
                    break
                }
            }

            actualizerJobs.values.forEach { it.cancelAndJoin() }
            actualizerJobs.clear()
            indexJobs.values.forEach { it.cancelAndJoin() }
            indexJobs.clear()
            devKitJobs.values.forEach { it.cancelAndJoin() }
            devKitJobs.clear()
            devKitReloads.clear()

            // A provider call can load a dev kit jar at any moment.
            // Under devKitLoadLock, the jar and its watch are either cleared together or registered after the reset.
            // The reset waits for the registrations first: such a wait under devKitLoadLock would block provider calls.
            withContext(Dispatchers.IO) {
                fileWatcher.resetBlocking { reset ->
                    devKitLoadLock.withLock {
                        pluginsCache.clear()
                        lifecycleCache.clear()
                        devKitSources.clear()
                        devKitDetections.clear()
                        devKitPending.clear()

                        reset()
                    }
                }
            }

            and()
        } finally {
            actualizerLock.unlock()
            indexLock.unlock()
        }
    }

    fun clearState() {
        scope.launch(CoroutineName("clear-state")) {
            logger.debug("Clearing state")

            internalClearStateNoInvalidate {
                reregisterWatchers()
                invalidateKotlinPluginCache()
            }
        }
    }

    fun clearCaches() {
        scope.launch(CoroutineName("clear-caches")) {
            logger.debug("Clearing caches")

            internalClearStateNoInvalidate {
                cacheDir()?.let {
                    val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()

                    @OptIn(ExperimentalPathApi::class)
                    runCatchingExceptCancellation {
                        withContext(Dispatchers.IO) {
                            it.resolve(kotlinIdeVersion).deleteRecursively()
                        }
                    }.onFailure { e ->
                        logger.warn("Failed to delete cache directory for $kotlinIdeVersion", e)
                    }
                }

                reregisterWatchers()
                invalidateKotlinPluginCache()
            }
        }
    }

    private val autoUpdateJob = AtomicReference<Job?>(null)
    private fun resetAutoupdates() {
        autoUpdateJob.getAndSet(null)?.cancel()

        if (!state.autoUpdate) {
            return
        }

        val newJob = scope.launch(CoroutineName("actualizer-root"), start = CoroutineStart.LAZY) {
            supervisorScope {
                launch(CoroutineName("actualizer-loop")) {
                    while (isActive) {
                        delay(state.updateInterval.minutes)
                        logger.debug("Scheduled actualize triggered")

                        runActualization()
                    }
                }
            }
        }

        if (!autoUpdateJob.compareAndSet(null, newJob)) {
            newJob.cancel()
        } else {
            newJob.start()
        }
    }

    init {
        resetAutoupdates()

        val fileWatcherDispatcher = fileWatcherThread.asCoroutineDispatcher()

        scope.launch(fileWatcherDispatcher + CoroutineName("file-watcher")) {
            try {
                reregisterWatchers()
                while (true) {
                    try {
                        fileWatcher.processOneEvent()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.error("File watcher loop failed", e)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                // Scope cancelled (project closing); propagate so the coroutine completes as
                // cancelled rather than completed — required for structured concurrency.
                throw e
            } catch (_: Exception) {
                // File watching is best-effort; a dead loop must not crash the storage service.
            }
        }

        scope.coroutineContext.job.invokeOnCompletion {
            pluginsCache.clear()
            lifecycleCache.clear()
            actualizerJobs.clear()
            indexJobs.clear()
            devKitJobs.clear()
            devKitReloads.clear()
            devKitSources.clear()
            devKitDetections.clear()
            devKitPending.clear()
            fileWatcher.close()
            fileWatcherThread.shutdown()
            invalidationJob.get()?.cancel()
            logger.debug("Storage closed")
        }

        project.service<KefsExceptionAnalyzerService>().start()
    }

    private suspend fun reregisterWatchers() {
        val settings = project.service<KefsSettings>().safeState()
        val localRepoPaths = settings.repositories
            .filter { it.type == KotlinArtifactsRepository.Type.PATH }
            .mapNotNull { runCatching { Path(it.value).toAbsolutePath().normalize() }.getOrNull() }
            .distinct()

        for (repoPath in localRepoPaths) {
            fileWatcher.registerLocalRepo(repoPath)
        }

        val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()
        val versionCacheDir = cacheDir()?.resolve(kotlinIdeVersion) ?: return

        withContext(Dispatchers.IO) {
            versionCacheDir.createDirectories()
        }

        fileWatcher.registerCacheDir(versionCacheDir)
    }

    private fun handleLocalRepoChange(repoRoot: Path) {
        logger.debug("File watcher detected changes in local repo: $repoRoot")

        val settings = project.service<KefsSettings>().safeState()
        val matchingRepoNames = settings.repositories
            .filter { it.type == KotlinArtifactsRepository.Type.PATH }
            .filter { runCatching { Path(it.value).toAbsolutePath().normalize() }.getOrNull() == repoRoot }
            .map { it.name }
            .toSet()

        if (matchingRepoNames.isNotEmpty()) {
            val pluginsToActualize = settings.plugins.filter { plugin ->
                plugin.enabled && plugin.repositories.any { it.name in matchingRepoNames }
            }

            for (plugin in pluginsToActualize) {
                val cached = pluginsCache[plugin.name] ?: continue
                actualizePlugin(plugin, cached)
            }
        }

        // dev kit jars located in a local repo are watched as a part of it
        recheckDevKitJars(repoRoot)
    }

    fun runActualization() {
        logger.debug("Requested actualization")
        recheckDevKitJars(null)

        val configured = project.service<KefsSettings>().safeState().plugins
        pluginsCache.forEach { (pluginName, artifacts) ->
            // dev kit plugins are not configured, their jars are not looked up in repositories
            val plugin = configured.find { it.name == pluginName }
                ?: return@forEach

            actualizePlugin(plugin, artifacts)
        }
    }

    fun requestStatuses() {
        logger.debug("Requested statuses")

        val reporter = project.service<KefsExceptionReporter>()
        forEachState { pluginName, mavenId, requestedVersion, state ->
            val status =
                if (state is ArtifactState.Cached && reporter.hasExceptions(pluginName, mavenId, requestedVersion)) {
                    ArtifactStatus.ExceptionInRuntime(
                        jarId = JarId(pluginName, mavenId, requestedVersion, state.resolvedVersion)
                    )
                } else {
                    state.toStatus()
                }

            statusPublisher.updateVersion(
                pluginName = pluginName,
                mavenId = mavenId,
                requestedVersion = requestedVersion,
                status = status,
            )
        }
    }

    fun requestDiscovery(): List<KotlinPluginDiscoveryUpdater.Discovery> {
        logger.debug("Requested discovery")

        return forEachState { pluginName, mavenId, _, state ->
            if (state is ArtifactState.Cached) {
                KotlinPluginDiscoveryUpdater.Discovery(
                    pluginName = pluginName,
                    mavenId = mavenId,
                    requestedVersion = state.requestedVersion,
                    resolvedVersion = state.resolvedVersion,
                    origin = state.origin,
                    jar = state.jar.path,
                    checksum = state.jar.checksum,
                    isLocal = state.jar.isLocal,
                    kotlinVersionMismatch = state.jar.kotlinVersionMismatch,
                )
            } else {
                null
            }
        }.filterNotNull()
    }

    suspend fun getLocationFor(partial: PartialJarId): Path? {
        if (partial.pluginName == null) {
            return null
        }

        if (partial.mavenId != null && partial.requested != null) {
            val pluginKey = RequestedPluginKey(partial.mavenId, partial.requested)
            return (pluginsCache[partial.pluginName]?.get(pluginKey) as? ArtifactState.Cached)?.jar?.path
        }

        val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()
        return cacheDir()
            ?.resolve(kotlinIdeVersion)
            ?.resolve(partial.pluginName)
            ?.let { if (partial.requested != null) it.resolve(partial.requested.value) else it }
    }

    fun getFailedToFetchMessageFor(pluginName: String, mavenId: String, requestedVersion: RequestedVersion): String? {
        val resolved = RequestedPluginKey(mavenId, requestedVersion)

        return when (val state = pluginsCache[pluginName]?.get(resolved)) {
            is ArtifactState.FailedToFetch -> state.message
            is ArtifactState.NotFound -> state.message
            else -> null
        }
    }

    private fun <T> forEachState(doSomething: (String, String, RequestedVersion, ArtifactState) -> T): List<T> {
        val result = mutableListOf<T>()
        pluginsCache.entries.forEach { (pluginName, artifacts) ->
            artifacts.forEach { (artifact, state) ->
                val item = doSomething(pluginName, artifact.mavenId, artifact.requestedVersion, state)
                result.add(item)
            }
        }
        return result
    }

    private fun actualizePlugin(
        plugin: KotlinPluginDescriptor,
        artifacts: Map<RequestedPluginKey, ArtifactState>,
    ) {
        // a configured plugin can share its name with a dev kit one, whose jars are not looked up in repositories
        val devKitKeys = devKitSources.values.filter { it.pluginName == plugin.name }.map { it.key }.toSet()

        artifacts.keys.filter { it !in devKitKeys }.distinctBy { it.requestedVersion }.forEach { key ->
            scope.actualize(VersionedKotlinPluginDescriptor(plugin, key.requestedVersion))
        }
    }

    private fun CoroutineScope.actualize(plugin: VersionedKotlinPluginDescriptor) {
        val descriptor = plugin.descriptor
        val currentJob = actualizerJobs[plugin]
        if (currentJob != null && currentJob.isActive) {
            logger.debug("Actualize plugins job is already running (${plugin.descriptor.name}, ${plugin.requestedVersion})")
            return
        }

        val anyJarChanged = AtomicBoolean(false)

        val nextJob = launch(context = CoroutineName("jar-fetcher-${descriptor.name}"), start = CoroutineStart.LAZY) {
            statusPublisher.updatePlugin(descriptor.name, ArtifactStatus.InProgress)

            val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()

            val destination = cacheDirectory(
                kotlinIdeVersion = kotlinIdeVersion,
                pluginName = descriptor.name,
                requestedVersion = plugin.requestedVersion,
            ) ?: run {
                statusPublisher.updatePlugin(descriptor.name, ArtifactStatus.FailedToFetch("Internal error"))
                logger.error("Failed to find cache directory for ${descriptor.name} ${plugin.requestedVersion}")
                return@launch
            }

            val artifactsMap = pluginsCache
                .getOrPut(descriptor.name) { ConcurrentHashMap() }

            logger.debug("Actualize plugins job started (${plugin.descriptor.name}, ${plugin.requestedVersion})")

            val known = artifactsMap.entries
                .filter { (key, value) ->
                    plugin.descriptor.hasArtifact(key.mavenId) && key.requestedVersion == plugin.requestedVersion && value is ArtifactState.Cached
                }.associate { (k, v) ->
                    k.mavenId to (v as ArtifactState.Cached).jar
                }

            val selfUpdate = fileWatcher.markSelfUpdateStart()
            val bundleResult = runCatchingExceptCancellation(
                onCancellation = {
                    statusPublisher.updatePlugin(
                        pluginName = descriptor.name,
                        status = ArtifactStatus.FailedToFetch("Job was cancelled"),
                    )
                }
            ) {
                try {
                    KefsJarLocator.locateArtifacts(
                        versioned = plugin,
                        kotlinIdeVersion = kotlinIdeVersion,
                        dest = destination,
                        known = known,
                    )
                } finally {
                    selfUpdate.end()
                }
            }

            if (bundleResult.isFailure) {
                statusPublisher.updatePlugin(
                    pluginName = descriptor.name,
                    status = ArtifactStatus.FailedToFetch("Unexpected error"),
                )
                logger.error("Actualize plugins job failed (${plugin.descriptor.name})", bundleResult.exceptionOrNull())
                return@launch
            }

            val bundle = bundleResult.getOrThrow()

            logger.debug(
                """
                    |Actualize bundle (${plugin.descriptor.name}, ${plugin.requestedVersion}):
                    ${bundle.locatorResults.entries.joinToString("\n") { "| - ${it.key.id}: ${it.value.logStatus()}" }}
                """.trimMargin()
            )

            bundle.locatorResults.entries.forEach { (id, locatorResult) ->
                val resolvedKey = RequestedPluginKey(id.id, plugin.requestedVersion)

                var resolvedIsNew = false
                artifactsMap.compute(resolvedKey) { _, old ->
                    val oldChecksum = (old as? ArtifactState.Cached)?.jar?.checksum
                    if (locatorResult is LocatorResult.Cached && locatorResult.jar.checksum != oldChecksum) {
                        resolvedIsNew = true
                        anyJarChanged.compareAndSet(false, true)
                    }

                    locatorResult.state
                }

                if (resolvedIsNew) {
                    locatorResult as LocatorResult.Cached

                    discoveryPublisher.discoveredSync(
                        pluginName = descriptor.name,
                        mavenId = id.id,
                        requestedVersion = locatorResult.state.requestedVersion,
                        resolvedVersion = locatorResult.state.resolvedVersion,
                        origin = locatorResult.state.origin,
                        jar = locatorResult.jar.path,
                        checksum = locatorResult.jar.checksum,
                        isLocal = locatorResult.jar.isLocal,
                        kotlinVersionMismatch = locatorResult.jar.kotlinVersionMismatch,
                    )
                }

                val reporter = project.service<KefsExceptionReporter>()

                val hasExceptions = !resolvedIsNew && locatorResult is LocatorResult.Cached &&
                        reporter.hasExceptions(plugin.descriptor.name, id.id, plugin.requestedVersion)

                val status = if (hasExceptions) {
                    ArtifactStatus.ExceptionInRuntime(
                        jarId = JarId(
                            pluginName = plugin.descriptor.name,
                            mavenId = id.id,
                            requestedVersion = plugin.requestedVersion,
                            resolvedVersion = locatorResult.state.resolvedVersion,
                        )
                    )
                } else {
                    locatorResult.state.toStatus()
                }

                statusPublisher.updateVersion(
                    pluginName = descriptor.name,
                    mavenId = id.id,
                    requestedVersion = plugin.requestedVersion,
                    status = status,
                )
            }

            statusPublisher.redraw()
        }

        scope.launch(CoroutineName("actualize-plugins-job-starter-${descriptor.name}")) {
            actualizerLock.withLock {
                val running = actualizerJobs.computeIfAbsent(plugin) { nextJob }
                if (running != nextJob) {
                    nextJob.cancel()
                    return@withLock
                }

                nextJob.invokeOnCompletion { cause ->
                    actualizerJobs.compute(plugin) { _, it ->
                        if (it === nextJob) null else it
                    }

                    if (cause != null || nextJob.isCancelled) {
                        return@invokeOnCompletion
                    }

                    if (anyJarChanged.get()) {
                        invalidateKotlinPluginCache()
                    }
                }

                nextJob.start()
            }
        }
    }

    fun getPluginPath(requested: RequestedKotlinPluginDescriptor): Path? {
        // If invalidation is pending, return null
        if (invalidationJob.get() != null) {
            logger.debug("Invalidation pending ${requested.descriptor.name}:${requested.artifact.id} (${requested.requestedVersion})")
            return null
        }

        // Check lifecycle cache first - returns cached value if lifecycle is active
        val lifecycleCacheKey = requested.descriptor.name to requested.requestedVersion
        lifecycleCache[lifecycleCacheKey]?.let { cachedResult ->
            val cachedPath = cachedResult.getValue(requested.artifact.id)
            logger.debug("Lifecycle cached value found for ${requested.descriptor.name}:${requested.artifact.id} (${requested.requestedVersion})")
            return cachedPath
        }

        val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()

        val pluginMap = pluginsCache.getOrPut(requested.descriptor.name) {
            ConcurrentHashMap()
        }

        val paths = requested.descriptor.ids.map {
            it.id to pluginMap[RequestedPluginKey(it.id, requested.requestedVersion)] as? ArtifactState.Cached
        }

        logger.debug(
            "Cached versions for ${requested.requestedVersion} (${requested.descriptor.name}): " +
                    "${
                        paths.filter { (_, cached) -> cached != null }
                            .map { (id, cached) -> "$id -> ${cached?.resolvedVersion}" }
                    }"
        )

        val allExist = paths.all { (_, cached) -> cached?.jar?.path?.exists() == true }
        val differentVersions = paths.distinctBy { (_, cached) -> cached?.resolvedVersion }.count()

        // return not null only when all requested plugins are present and have the same version
        if (!allExist || differentVersions != 1) {
            logger.debug("Requested plugins not found in full (${requested.descriptor.name}, ${requested.requestedVersion})")
            // no requested version is present for all requested plugins, or versions are not equal
            updateCacheFromDisk(requested, pluginMap, kotlinIdeVersion)
            return null
        }

        lifecycleCache[lifecycleCacheKey] = paths
            .associate { it }
            .mapValues { (_, state) ->
                state!!.jar.path // non-null by allExist guaranteed
            }

        logger.debug("All ${paths.size} version(s) for ${requested.requestedVersion} (${requested.descriptor.name}) are present")

        val state = paths.find { (id, _) -> id == requested.artifact.id }?.second
            ?: error("Should not happen")

        val reporter = project.service<KefsExceptionReporter>()

        val hasExceptions = reporter.hasExceptions(
            pluginName = requested.descriptor.name,
            mavenId = requested.artifact.id,
            requestedVersion = requested.requestedVersion,
        )

        val status = if (hasExceptions) {
            ArtifactStatus.ExceptionInRuntime(
                jarId = JarId(
                    pluginName = requested.descriptor.name,
                    mavenId = requested.artifact.id,
                    requestedVersion = requested.requestedVersion,
                    resolvedVersion = state.resolvedVersion,
                )
            )
        } else {
            state.toStatus()
        }

        statusPublisher.updateVersion(
            pluginName = requested.descriptor.name,
            mavenId = requested.artifact.id,
            requestedVersion = requested.requestedVersion,
            status = status,
        )

        return state.jar.path
    }

    /**
     * Loads a dev kit jar in this call when nothing is provided for the jar yet,
     * so the IDE doesn't have to request the jar again.
     * The returned jar is already watched for hot-reload and analyzed for exception matching.
     */
    fun getDevKitPluginPath(userSuppliedPluginJar: Path): DevKitLookup {
        if (userSuppliedPluginJar.extension != "jar") {
            return DevKitLookup.NotDevKit
        }

        val source = runCatching { userSuppliedPluginJar.toAbsolutePath().normalize() }.getOrNull()
            ?: return DevKitLookup.NotDevKit

        val known = devKitSources[source]
        val stamp = KefsDevKit.stampOf(source)
        val registry = project.service<KefsDevKitRegistry>()

        if (known == null) {
            val detection = stamp?.let { detectDevKit(source, it) }
            val info = (detection as? DevKitDetection.DevKit)?.info
            if (info == null) {
                if (detection is DevKitDetection.Incomplete) {
                    // the jar is still being written, it may turn out to be a dev kit one
                    loadDevKitJarLater(source)
                }
                return DevKitLookup.NotDevKit
            }

            if (!registry.isEnabled(info.pluginId)) {
                // make the disabled plugin visible in the UI, so it can be enabled back
                if (registry.register(info.pluginId, KefsDevKit.artifactAndVersion(source).first)) {
                    statusPublisher.redraw()
                }
                return DevKitLookup.Found(null)
            }
        } else if (!registry.isEnabled(known.pluginName)) {
            return DevKitLookup.Found(null)
        }

        if (invalidationJob.get() != null) {
            logger.debug("Invalidation pending for the dev kit jar $source")
            return DevKitLookup.Found(null)
        }

        val oldState = known?.let { pluginsCache[it.pluginName]?.get(it.key) }

        if (known != null) {
            // a missing jar is expected to be back after a rebuild
            val isChanged = stamp != null && stamp != known.stamp

            when (oldState) {
                // The last loaded jar is used until the changed one is loaded and the IDE is invalidated:
                // all requests of one analysis pass get the same jar.
                // If the content turns out to be the same, there is no invalidation and the IDE keeps this answer.
                is ArtifactState.Cached -> if (oldState.jar.path.exists()) {
                    if (isChanged) {
                        loadDevKitJar(source)
                    }

                    publishDevKitStatus(known, oldState, isNew = false)
                    return DevKitLookup.Found(oldState.jar.path)
                }

                // the same jar would fail the same way, wait for it to change
                is ArtifactState.FailedToFetch -> if (!isChanged) {
                    devKitPending.add(source)
                    return DevKitLookup.Found(null)
                }

                else -> {}
            }
        }

        if (stamp == null) {
            return loadDevKitJarLater(source)
        }

        // Nothing is provided for the jar yet, so there is nothing to keep consistent: the jar is loaded right here.
        return when (val load = loadDevKitJarBlocking(source, stamp, isLastAttempt = false)) {
            is DevKitLoad.Done -> {
                // a cached jar that was deleted is in use by the earlier requests
                val wasProvided = oldState is ArtifactState.Cached

                val isAnswerChanged = if (load.path == null) {
                    devKitPending.add(source)
                    load.changed
                } else {
                    devKitPending.remove(source) || (wasProvided && load.changed)
                }

                if (isAnswerChanged) {
                    // the earlier requests for the jar got a different path
                    invalidateKotlinPluginCache()
                }

                DevKitLookup.Found(load.path)
            }

            is DevKitLoad.NotDevKit -> {
                if (load.changed) {
                    invalidateKotlinPluginCache()
                }

                DevKitLookup.NotDevKit
            }

            DevKitLoad.Incomplete, DevKitLoad.Retry -> loadDevKitJarLater(source)
        }
    }

    /**
     * For a jar that can't be loaded right now, for example, when it is being written.
     * A background job loads the jar once it is complete and invalidates the IDE plugin caches,
     * so the IDE requests the jar again.
     */
    private fun loadDevKitJarLater(source: Path): DevKitLookup {
        devKitPending.add(source)
        loadDevKitJar(source)
        return DevKitLookup.Found(null)
    }

    private fun detectDevKit(source: Path, stamp: FileStamp): DevKitDetection {
        devKitDetections[source]?.let { (detectedStamp, detection) ->
            if (detectedStamp == stamp) {
                return detection
            }
        }

        return KefsDevKit.inspect(source).also {
            devKitDetections[source] = stamp to it
        }
    }

    private fun recheckDevKitJars(dir: Path?) {
        // Incomplete jars may not have a plugin id yet, but their watched sources still need to be rechecked.
        val incompleteSources = devKitDetections.filterValues { (_, detection) ->
            detection is DevKitDetection.Incomplete
        }.keys

        // a pending jar can be unknown yet, for example, when it disappeared before it was loaded
        (devKitSources.keys + incompleteSources + devKitPending).forEach { source ->
            if (dir != null && !source.startsWith(dir)) {
                return@forEach
            }

            // a missing jar is expected to be back after a rebuild
            val stamp = KefsDevKit.stampOf(source) ?: return@forEach
            if (stamp != devKitSources[source]?.stamp) {
                loadDevKitJar(source)
            }
        }
    }

    private fun loadDevKitJar(source: Path) {
        devKitJobs.compute(source) { _, running ->
            if (running?.isActive == true) {
                logger.debug("Dev kit jar is already being loaded: $source")
                // the job may be past its last check of the jar, make it check again
                devKitReloads.add(source)
                running
            } else {
                scope.launch(CoroutineName("devkit-loader-${source.name}")) {
                    val job = coroutineContext.job

                    // watch the jar first, so the changes made during the load are not missed
                    source.parent?.let { fileWatcher.registerDevKitDir(it) }

                    while (true) {
                        devKitReloads.remove(source)

                        // a jar can be requested or reported by the file watcher while it is still being written
                        val stamp = awaitStableStamp(source)
                        if (stamp != null && loadDevKitJar(source, stamp)) {
                            invalidateKotlinPluginCache()
                        }

                        // The job is removed in the same step that decides it is done.
                        // A request that comes later starts a new one.
                        val remaining = devKitJobs.compute(source) { _, current ->
                            when {
                                current !== job -> current
                                source in devKitReloads || KefsDevKit.stampOf(source) != stamp -> current
                                else -> null
                            }
                        }

                        if (remaining !== job) {
                            break
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitStableStamp(source: Path): FileStamp? {
        var stamp = KefsDevKit.stampOf(source) ?: return null
        repeat(DEVKIT_STABILITY_ATTEMPTS) {
            delay(DEVKIT_STABILITY_DELAY_MS)
            val next = KefsDevKit.stampOf(source) ?: return null
            if (next == stamp) {
                return stamp
            }
            stamp = next
        }
        return stamp
    }

    /**
     * Loads the dev kit jar in the background, see [loadDevKitJarBlocking].
     * Returns true if the IDE has to ask for the jar again.
     */
    private suspend fun loadDevKitJar(source: Path, stamp: FileStamp): Boolean {
        repeat(DEVKIT_COPY_ATTEMPTS) { attempt ->
            val load = withContext(Dispatchers.IO) {
                loadDevKitJarBlocking(source, stamp, isLastAttempt = attempt == DEVKIT_COPY_ATTEMPTS - 1)
            }

            when (load) {
                is DevKitLoad.Done -> {
                    val wasPending = load.path != null && devKitPending.remove(source)
                    return load.changed || wasPending
                }

                is DevKitLoad.NotDevKit -> {
                    devKitPending.remove(source)
                    return load.changed
                }

                // the jar is loaded once it is written in full and its stamp changes
                DevKitLoad.Incomplete -> return false

                DevKitLoad.Retry -> delay(DEVKIT_STABILITY_DELAY_MS)
            }
        }

        return false
    }

    /**
     * Copies the dev kit jar into the cache dir and registers it as loaded.
     * When the function returns a path, the directory of the source jar is already watched for hot-reload
     * and the classes of the jar are already known to the exception analyzer.
     *
     * Does only blocking IO, so a provider call can return the jar to the IDE at once.
     * With [isLastAttempt] set to false, the function gives [DevKitLoad.Retry] and registers nothing
     * when it can't copy the jar or can't watch its directory without a wait.
     */
    private fun loadDevKitJarBlocking(source: Path, stamp: FileStamp, isLastAttempt: Boolean): DevKitLoad {
        return devKitLoadLock.withLock {
            // Watch the jar first, so the changes made during the load are not missed.
            // No wait for a reset of the watcher under the lock: the reset waits for the walk of local repo trees.
            // The background job registers the watch before the load, so its last attempt goes on.
            val isWatched = source.parent?.let { fileWatcher.tryRegisterDevKitDir(it) } ?: true
            if (!isWatched && !isLastAttempt) {
                return DevKitLoad.Retry
            }

            doLoadDevKitJar(source, stamp, isLastAttempt)
        }
    }

    private fun doLoadDevKitJar(source: Path, stamp: FileStamp, isLastAttempt: Boolean): DevKitLoad {
        val known = devKitSources[source]
        val oldState = known?.let { pluginsCache[it.pluginName]?.get(it.key) }

        val info = when (val detection = detectDevKit(source, stamp)) {
            is DevKitDetection.DevKit -> detection.info

            DevKitDetection.Incomplete -> {
                // what is already loaded is kept, the jar is loaded once it is written in full
                logger.debug("Dev kit jar can't be read yet: $source")
                return DevKitLoad.Incomplete
            }

            DevKitDetection.NotDevKit -> {
                logger.debug("Not a dev kit jar: $source")
                if (known != null) {
                    devKitSources.remove(source)
                    pluginsCache[known.pluginName]?.remove(known.key)
                }
                return DevKitLoad.NotDevKit(changed = oldState is ArtifactState.Cached)
            }
        }

        val (artifact, version) = KefsDevKit.artifactAndVersion(source)
        val pluginName = info.pluginId

        // jars with the same name from different locations are different versions for the UI
        val isNameTaken = devKitSources.any { (otherSource, other) ->
            otherSource != source && other.pluginName == pluginName &&
                    other.key == RequestedPluginKey(artifact, version.requested())
        }
        val requestedVersion = when {
            isNameTaken -> "$version-${Integer.toHexString(source.hashCode())}"
            else -> version
        }.requested()

        val key = RequestedPluginKey(artifact, requestedVersion)
        val loaded = DevKitSource(pluginName, key, stamp)

        if (known != null && (known.pluginName != pluginName || known.key != key)) {
            pluginsCache[known.pluginName]?.remove(known.key)
        }

        if (project.service<KefsDevKitRegistry>().register(pluginName, artifact)) {
            statusPublisher.redraw()
        }

        statusPublisher.updateVersion(pluginName, artifact, requestedVersion, ArtifactStatus.InProgress)

        val artifactsMap = pluginsCache.getOrPut(pluginName) { ConcurrentHashMap() }

        val ideBuild = PluginManagerCore.buildNumber
        val compatibility = KefsDevKitVersions.compatibility(
            sinceBuild = info.sinceBuild,
            untilBuild = info.untilBuild,
            ideBuild = ideBuild,
        )

        if (compatibility != DevKitCompatibility.Supported) {
            // not a 'when': Kotlin of IDE 251-253 doesn't count the smart cast for exhaustiveness
            val reason = if (compatibility == DevKitCompatibility.TooOld) {
                "older than ${info.sinceBuild}"
            } else {
                "newer than ${info.untilBuild}"
            }

            logger.warn("The dev kit jar $source doesn't support IJ $ideBuild, since it's $reason")

            val failed = ArtifactState.FailedToFetch(
                if (info.untilBuild != null)
                    KefsBundle.message(
                        "devkit.unsupported.ide.range.closed",
                        ideBuild,
                        info.sinceBuild,
                        info.untilBuild,
                    )
                else KefsBundle.message(
                    "devkit.unsupported.ide.range.open",
                    ideBuild,
                    info.sinceBuild,
                )
            )
            artifactsMap[key] = failed
            devKitSources[source] = loaded
            publishDevKitStatus(loaded, failed, isNew = false)
            statusPublisher.redraw()

            return DevKitLoad.Done(null, changed = oldState is ArtifactState.Cached)
        }

        // There is no upper bound: the newest build of the plugin is loaded into a newer IDE.
        // If it fails there, the mismatch is reported and the jar is unloaded, see unloadIncompatibleDevKitJars.
        val kotlinVersionMismatch = compatibility.takeIf { info.untilBuild == null }
            ?.let {
                KotlinVersionMismatch(
                    ideVersion = ideBuild.asString(),
                    jarVersion = info.sinceBuild.asString()
                )
            }

        // a cached jar that was deleted is restored under the same name, the IDE has to be told to ask for it again
        val isOldJarMissing = (oldState as? ArtifactState.Cached)?.jar?.path?.exists() == false

        val selfUpdate = fileWatcher.markSelfUpdateStart()
        val jarResult = try {
            runCatchingExceptCancellation {
                copyDevKitJar(source, stamp, pluginName, artifact, requestedVersion, kotlinVersionMismatch)
            }
        } finally {
            selfUpdate.end()
        }

        val jar = jarResult.getOrElse { e ->
            if (!isLastAttempt) {
                // the failure may be transient, e.g. the jar is locked or is replaced right now
                logger.debug("Failed to copy the dev kit jar $source: $e")
                return DevKitLoad.Retry
            }

            logger.warn("Failed to load the dev kit jar $source", e)

            if (oldState is ArtifactState.Cached && !isOldJarMissing && artifactsMap[key] === oldState) {
                // what is already loaded is kept, the jar is loaded again once it changes
                devKitSources[source] = loaded
                publishDevKitStatus(loaded, oldState, isNew = false)
                return DevKitLoad.Done(oldState.jar.path, changed = false)
            }

            val failed = ArtifactState.FailedToFetch("Failed to copy $source: ${e::class}: ${e.message}")
            artifactsMap[key] = failed
            devKitSources[source] = loaded
            publishDevKitStatus(loaded, failed, isNew = false)
            statusPublisher.redraw()

            return DevKitLoad.Done(null, changed = oldState is ArtifactState.Cached)
        }

        val isNew = isOldJarMissing || (oldState as? ArtifactState.Cached)?.jar?.let {
            it.checksum != jar.checksum || it.path != jar.path
        } ?: true

        val state = ArtifactState.Cached(
            jar = jar,
            requestedVersion = requestedVersion,
            resolvedVersion = requestedVersion.asResolvedForDiskSearch(),
            criteria = KotlinPluginDescriptor.VersionMatching.EXACT,
            origin = KefsDevKit.repository(source),
        )

        artifactsMap[key] = state
        devKitSources[source] = loaded

        logger.debug(
            "Loaded the dev kit jar $source (${info.pluginId}, compatibility range: ${info.sinceBuild}..${info.untilBuild}) " +
                    "as ${jar.path.name}, new: $isNew"
        )

        if (isNew) {
            // the exception analyzer knows the classes of the jar before the IDE gets it
            discoveryPublisher.discoveredBlocking(
                KotlinPluginDiscoveryUpdater.Discovery(
                    pluginName = pluginName,
                    mavenId = artifact,
                    requestedVersion = state.requestedVersion,
                    resolvedVersion = state.resolvedVersion,
                    origin = state.origin,
                    jar = jar.path,
                    checksum = jar.checksum,
                    isLocal = jar.isLocal,
                    kotlinVersionMismatch = jar.kotlinVersionMismatch,
                ),
                redrawAfterUpdate = true,
            )
        }

        publishDevKitStatus(loaded, state, isNew)
        statusPublisher.redraw()

        return DevKitLoad.Done(jar.path, changed = isNew)
    }

    private fun copyDevKitJar(
        source: Path,
        stamp: FileStamp,
        pluginName: String,
        artifact: String,
        requestedVersion: RequestedVersion,
        kotlinVersionMismatch: KotlinVersionMismatch?,
    ): Jar {
        val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()
        val destination = cacheDirBlocking()
            ?.resolve(kotlinIdeVersion)
            ?.resolve(pluginName)
            ?.resolve(requestedVersion.value)
            ?.createDirectories()
            ?: error("Failed to find cache directory for $pluginName $requestedVersion")

        val checksum = md5(source).asChecksum()

        // A provider call doesn't wait for the jar to be written in full, so partial content must not get into the cache.
        // The same stamp before and after the read means that the content is the one that was detected.
        if (KefsDevKit.stampOf(source) != stamp) {
            throw IOException("The jar was changed while it was being read: $source")
        }

        val sourceId = KefsDevKit.sourceId(source)
        val jarPath = destination.resolve(KefsDevKit.cachedJarName(artifact, sourceId, checksum))

        if (!jarPath.exists() || md5(jarPath).asChecksum() != checksum) {
            // the name is unique: another project or IDE may be copying the same jar right now
            val temp = Files.createTempFile(destination, "${jarPath.name}.", ".tmp")
            try {
                Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING)

                if (md5(temp).asChecksum() != checksum) {
                    throw IOException("The jar was changed while it was being copied: $source")
                }

                Files.move(temp, jarPath, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                runCatching { Files.deleteIfExists(temp) }
            }
        }

        // Previous versions of the jar, the ones still loaded by the IDE may fail to be deleted.
        // Only the jars of this source are deleted, the others belong to other projects.
        runCatching {
            destination.listDirectoryEntries()
                .filter { it != jarPath && KefsDevKit.isCachedJarOf(artifact, sourceId, it.name) }
                .forEach { stale -> runCatching { Files.deleteIfExists(stale) } }
        }

        return Jar(path = jarPath, checksum = checksum, isLocal = true, kotlinVersionMismatch = kotlinVersionMismatch)
    }

    /**
     * [KefsCacheDirActivity] resolves the cache dir at the project startup.
     * A provider call that comes before the end of the resolution waits for it.
     */
    private fun cacheDirBlocking(): Path? {
        return cacheDirPath ?: runBlocking { cacheDir() }
    }

    /**
     * Dev kit jars have no upper bound for the Kotlin version, so the newest build of a plugin is loaded
     * into an IDE that is newer than all of its builds. If such a jar turns out to be binary incompatible,
     * it is not provided to the IDE anymore, until it is rebuilt.
     */
    fun unloadIncompatibleDevKitJars(ids: Collection<JarId>, exception: Throwable) {
        var unloaded = false

        devKitSources.forEach { (source, known) ->
            val isMatched = ids.any {
                it.pluginName == known.pluginName &&
                        it.mavenId == known.key.mavenId &&
                        it.requestedVersion == known.key.requestedVersion
            }
            if (!isMatched) {
                return@forEach
            }

            val artifactsMap = pluginsCache[known.pluginName] ?: return@forEach
            val state = artifactsMap[known.key] as? ArtifactState.Cached ?: return@forEach
            val mismatch = state.jar.kotlinVersionMismatch ?: return@forEach

            val failed = ArtifactState.FailedToFetch(
                KefsBundle.message(
                    "devkit.unloaded.newer.ide",
                    mismatch.ideVersion,
                    mismatch.jarVersion,
                    "${exception::class.java.name}: ${exception.message}",
                )
            )

            // the jar could have been reloaded in the meantime
            if (!artifactsMap.replace(known.key, state, failed)) {
                return@forEach
            }

            logger.warn(
                "Unloaded the dev kit jar $source: it failed in the IDE with build ${mismatch.ideVersion}, " +
                        "it declares open-ended compatibility since ${mismatch.jarVersion}"
            )

            publishDevKitStatus(known, failed, isNew = false)
            unloaded = true
        }

        if (unloaded) {
            statusPublisher.redraw()
            invalidateKotlinPluginCache()
        }
    }

    private fun publishDevKitStatus(source: DevKitSource, state: ArtifactState, isNew: Boolean) {
        val mavenId = source.key.mavenId
        val requestedVersion = source.key.requestedVersion

        val cached = state as? ArtifactState.Cached
        val hasExceptions = !isNew && cached != null &&
                project.service<KefsExceptionReporter>().hasExceptions(source.pluginName, mavenId, requestedVersion)

        val status = if (cached != null && hasExceptions) {
            ArtifactStatus.ExceptionInRuntime(
                jarId = JarId(source.pluginName, mavenId, requestedVersion, cached.resolvedVersion)
            )
        } else {
            state.toStatus()
        }

        statusPublisher.updateVersion(source.pluginName, mavenId, requestedVersion, status)
    }

    private fun updateCacheFromDisk(
        requested: RequestedKotlinPluginDescriptor,
        pluginMap: ConcurrentHashMap<RequestedPluginKey, ArtifactState>,
        kotlinIdeVersion: String,
    ) {
        if (indexJobs[requested]?.isActive == true) {
            logger.debug("Update cache from disk job is already running for ${requested.descriptor.name} (${requested.requestedVersion})")
            return
        }

        val nextJob = scope.launch(
            context = CoroutineName(
                "update-cache-from-disk-${requested.descriptor.name}-${requested.requestedVersion}"
            ),
            start = CoroutineStart.LAZY,
        ) {
            logger.debug("Updating cache from disk for ${requested.descriptor.name} (${requested.requestedVersion})")

            val paths = requested.descriptor.ids.map {
                val artifact = RequestedKotlinPluginDescriptor(
                    descriptor = requested.descriptor,
                    requestedVersion = requested.requestedVersion,
                    artifact = it,
                )

                findArtifactAndUpdateMap(
                    pluginMap = pluginMap,
                    requested = artifact,
                    kotlinIdeVersion = kotlinIdeVersion,
                )
            }

            logger.debug(
                "On disk versions for ${requested.descriptor.name}:${requested.requestedVersion}: " +
                        "${paths.map { "${it.mavenId} -> ${it.jar?.path?.name}" }}"
            )

            val distinct = paths.distinctBy { it.resolvedVersion }
            if (paths.any { it.jar == null || it.resolvedVersion == null } || distinct.size != 1) {
                logger.debug("Some versions are missing for ${requested.descriptor.name} (${requested.requestedVersion})")
                scope.actualize(requested)

                return@launch
            }

            invalidateKotlinPluginCache()

            logger.debug("Cache from disk update finished for ${requested.descriptor.name} (${requested.requestedVersion})")
        }

        scope.launch(CoroutineName("index-plugins-job-starter-${requested.descriptor.name}-${requested.requestedVersion}")) {
            indexLock.withLock {
                val running = indexJobs.computeIfAbsent(requested) { nextJob }
                if (running != nextJob) {
                    nextJob.cancel()
                    return@withLock
                }

                nextJob.invokeOnCompletion {
                    indexJobs.compute(requested) { _, it ->
                        if (it === nextJob) null else it
                    }
                }

                nextJob.start()
            }
        }
    }

    private suspend fun findArtifactAndUpdateMap(
        pluginMap: ConcurrentHashMap<RequestedPluginKey, ArtifactState>,
        requested: RequestedKotlinPluginDescriptor,
        kotlinIdeVersion: String,
    ): StoredJar = withContext(Dispatchers.IO) {
        val requestedPlugin = RequestedPluginKey(requested.artifact.id, requested.requestedVersion)
        val state = pluginMap.compute(requestedPlugin) { _, old ->
            when {
                old is ArtifactState.Cached && Files.exists(old.jar.path) -> old
                else -> null
            }
        }

        if (state != null) {
            val cached = (state as ArtifactState.Cached)
            return@withContext StoredJar(
                mavenId = requested.artifact.id,
                resolvedVersion = cached.resolvedVersion,
                jar = cached.jar,
            )
        }

        val basePath = cacheDirectory(
            kotlinIdeVersion = kotlinIdeVersion,
            pluginName = requested.descriptor.name,
            requestedVersion = requested.requestedVersion,
        ) ?: return@withContext StoredJar(requested.artifact.id, null, null)

        val scanResult = runCatchingExceptCancellation {
            KefsDiskScanner.findMatchingJar(
                basePath = basePath,
                artifact = requested.artifact,
                kotlinIdeVersion = kotlinIdeVersion,
                replacement = requested.descriptor.replacement,
                matchFilter = requested.asMatchFilter(),
            )
        }.getOrNull() ?: return@withContext StoredJar(requested.artifact.id, null, null)

        val (resolvedVersion, resolvedKotlinVersion, found) = scanResult

        val validated = KefsDiskScanner.validateCachedJar(
            jarPath = found,
            kotlinIdeVersion = kotlinIdeVersion,
            resolvedKotlinVersion = resolvedKotlinVersion,
            resolvedVersion = resolvedVersion,
            repositories = requested.descriptor.repositories,
        ) ?: return@withContext StoredJar(requested.artifact.id, null, null)

        val newState = ArtifactState.Cached(
            jar = validated.jar,
            requestedVersion = requested.requestedVersion,
            resolvedVersion = resolvedVersion,
            criteria = requested.descriptor.versionMatching,
            origin = validated.origin,
        )

        pluginMap[requestedPlugin] = newState

        discoveryPublisher.discoveredSync(
            pluginName = requested.descriptor.name,
            mavenId = requested.artifact.id,
            resolvedVersion = resolvedVersion,
            requestedVersion = requested.requestedVersion,
            origin = validated.origin,
            jar = validated.jar.path,
            checksum = validated.jar.checksum,
            isLocal = validated.jar.isLocal,
            kotlinVersionMismatch = validated.jar.kotlinVersionMismatch,
        )

        StoredJar(
            mavenId = requested.artifact.id,
            resolvedVersion = resolvedVersion,
            jar = validated.jar,
        )
    }

    fun recordProviderCallStart() {
        providerCallInProgress.getAndIncrement()
    }

    fun recordProviderCallEnd() {
        lastProvideCallTimestamp.set(System.currentTimeMillis())
        providerCallInProgress.getAndDecrement()
    }

    fun invalidateKotlinPluginCache() {
        if (project.isDisposed) {
            return
        }

        // TODO: this is a workaround for KTIJ-37664 for IDE versions before 261
        //  remove when we drop support for them
        val newJob = scope.launch(
            context = CoroutineName("provider-debounce"),
            start = CoroutineStart.LAZY,
        ) {
            while (true) {
                if (providerCallInProgress.get() > 0) {
                    delay(invalidationDebounceMs)
                    continue
                }

                val timeSinceLastCall = System.currentTimeMillis() - lastProvideCallTimestamp.get()
                if (timeSinceLastCall >= invalidationDebounceMs) {
                    break
                }

                delay(invalidationDebounceMs - timeSinceLastCall)
            }

            doInvalidate()
        }.apply {
            invokeOnCompletion {
                invalidationJob.set(null)
            }
        }

        // Mark invalidation as pending, otherwise leave
        if (invalidationJob.compareAndSet(null, newJob)) {
            // Clear the lifecycle immediately
            lifecycleCache.clear()
            statusPublisher.reset()

            newJob.start()
            logger.debug("Invalidation job started")
        } else {
            logger.debug("Invalidation already pending")
        }
    }

    @OptIn(KaPlatformInterface::class)
    private fun doInvalidate() {
        val provider = KotlinCompilerPluginsProvider.getInstance(project)

        // clear Kotlin plugin caches
        if (provider is Disposable) {
            provider.dispose()
            logger.debug("Invalidated KotlinCompilerPluginsProvider after debounce")
        } else {
            logger.warn("Failed to invalidate the KotlinCompilerPluginsProvider")
        }
    }

    suspend fun reportsDir(): Path? {
        val kotlinIdeVersion = service<KotlinVersionService>().getKotlinIdePluginVersion()
        return cacheDir()
            ?.resolve(kotlinIdeVersion)
            ?.resolve("reports")
            ?.apply {
                withContext(Dispatchers.IO) {
                    createDirectories()
                }
            }
    }

    private suspend fun cacheDirectory(
        kotlinIdeVersion: String,
        pluginName: String,
        requestedVersion: RequestedVersion,
    ): Path? {
        return cacheDir()
            ?.resolve(kotlinIdeVersion)
            ?.resolve(pluginName)
            ?.resolve(requestedVersion.value)
            ?.apply {
                withContext(Dispatchers.IO) {
                    createDirectories()
                }
            }
    }
}

internal inline fun <T> runCatchingExceptCancellation(
    onCancellation: (Throwable) -> Unit = {},
    block: () -> T,
): Result<T> {
    return runCatching(block).also {
        if (it.isFailure) {
            val exception = it.exceptionOrNull() ?: return@also
            onCancellation(exception)
            if (exception is CancellationException) {
                throw exception
            }
        }
    }
}
