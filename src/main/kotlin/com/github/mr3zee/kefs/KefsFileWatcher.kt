package com.github.mr3zee.kefs

import com.intellij.openapi.diagnostic.thisLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.nio.file.ClosedWatchServiceException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.Watchable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.PathWalkOption
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.walk

internal interface FileWatcherCallback {
    fun onLocalRepoChange(repoRoot: Path)
    fun onCacheDirExternalChange()
    fun onDevKitDirChange(dir: Path) {}
}

internal class KefsFileWatcher(
    private val callback: FileWatcherCallback,
) : Closeable {
    @Volatile
    private var watchService: WatchService? = null
    @Volatile
    private var watchServiceUnavailable = false
    @Volatile
    private var closed = false

    // Thread locks: a provider call registers a dev kit dir without a coroutine.
    // Only blocking filesystem calls run under them.
    //
    // A reset takes the write lock and a registration takes the read lock.
    // So the walk of a local repo tree doesn't block the registration of a dev kit dir.
    private val resetLock = ReentrantReadWriteLock()

    // dev kit dirs are registered and restored one at a time
    private val devKitRegistrationLock = ReentrantLock()
    private val watchServiceLock = Any()

    private val watchedDirToRoot = ConcurrentHashMap<Path, Path>()
    private val watchedDirToKey = ConcurrentHashMap<Path, WatchKey>()
    private val registeredRoots = ConcurrentHashMap.newKeySet<Path>()
    private val localRepoRoots = ConcurrentHashMap.newKeySet<Path>()
    private val devKitRoots = ConcurrentHashMap.newKeySet<Path>()

    // parents of the dev kit dirs that are watched only to notice a deleted dev kit dir being created again
    private val devKitParentRoots = ConcurrentHashMap.newKeySet<Path>()
    private val lastDevKitRecoveryNanos = AtomicLong(0)
    private val cacheDirSelfUpdates = AtomicLong(0)
    private val selfUpdateEndTimestamp = AtomicLong(0)

    private val logger by lazy { thisLogger() }

    private suspend fun withRegistration(body: () -> Unit) {
        withContext(Dispatchers.IO) {
            resetLock.read(body)
        }
    }

    suspend fun registerLocalRepo(path: Path) {
        val normalized = path.toAbsolutePath().normalize()
        withRegistration {
            if (ensureWatchServiceInitialized(normalized) == null) return@withRegistration
            // Mark as a local repo root only once we know we will actually watch it, so a
            // concurrent reset() (which clears localRepoRoots) cannot leave a watched root
            // misclassified as a cache dir in processOneEvent.
            localRepoRoots.add(normalized)
            registerDirectoryTreeWatch(normalized)
        }
    }

    suspend fun registerCacheDir(path: Path) {
        val normalized = path.toAbsolutePath().normalize()
        withRegistration {
            if (ensureWatchServiceInitialized(normalized) == null) return@withRegistration
            registerDirectoryTreeWatch(normalized)
        }
    }

    /**
     * Watches a directory with a dev kit jar. Unlike local repos, only the directory itself is watched.
     *
     * Its parent is watched as well: a rebuild may delete the directory and create it again.
     * Missing watches are also checked once a second, so deleting the parent doesn't lose hot-reload.
     */
    suspend fun registerDevKitDir(path: Path) {
        val normalized = path.toAbsolutePath().normalize()
        withRegistration {
            devKitRegistrationLock.withLock {
                registerDevKitDirLocked(normalized)
            }
        }
    }

    /**
     * Same as [registerDevKitDir], for the callers that can't suspend. Doesn't wait for a reset.
     *
     * Returns false if a reset is in progress. The directory is not watched then.
     */
    fun tryRegisterDevKitDir(path: Path): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        if (normalized in devKitRoots && watchedDirToKey[normalized]?.isValid == true) return true

        val registration = resetLock.readLock()
        if (!registration.tryLock()) return false

        try {
            devKitRegistrationLock.withLock {
                registerDevKitDirLocked(normalized)
            }
        } finally {
            registration.unlock()
        }

        return true
    }

    private fun registerDevKitDirLocked(normalized: Path) {
        if (ensureWatchServiceInitialized(normalized) == null) return
        if (!registeredRoots.add(normalized)) return
        devKitRoots.add(normalized)
        if (!normalized.exists()) {
            registeredRoots.remove(normalized)
            return
        }

        runCatching {
            registerDirectoryWatch(normalized, normalized)
            registerDevKitParentWatch(normalized)
        }
    }

    private fun ensureWatchServiceInitialized(path: Path): WatchService? {
        watchService?.let { return it }

        // registrations run in parallel, only one of them creates the service
        synchronized(watchServiceLock) {
            // A provider call can come after the storage is closed. Nothing polls a watch service that is created then.
            if (closed) return null
            watchService?.let { return it }
            if (watchServiceUnavailable) return null

            val created = runCatching {
                path.fileSystem.newWatchService()
            }.getOrElse { e ->
                watchServiceUnavailable = true
                logger.warn("Failed to initialize file watch service; hot-reload disabled until next state refresh", e)
                null
            }

            watchService = created

            if (closed && created != null) {
                // close() doesn't take the lock and didn't see this service
                runCatching { created.close() }
                watchService = null
                return null
            }

            return created
        }
    }

    /**
     * A single self-update of the cache dir. [end] is idempotent, so each started
     * self-update decrements the counter exactly once no matter how many code paths
     * (finally blocks, cancellation handlers) call it. An unbalanced extra end() call
     * used to drive the counter to zero while another self-update was still in flight,
     * making the watcher treat the plugin's own downloads as external changes.
     */
    internal inner class SelfUpdateSession {
        private val ended = AtomicBoolean(false)

        fun end() {
            if (ended.compareAndSet(false, true)) {
                cacheDirSelfUpdates.decrementAndGet()
                selfUpdateEndTimestamp.set(System.currentTimeMillis())
            }
        }
    }

    fun markSelfUpdateStart(): SelfUpdateSession {
        cacheDirSelfUpdates.incrementAndGet()
        return SelfUpdateSession()
    }

    /**
     * Returns true if the cache dir is currently being updated by the locator,
     * or was updated recently (within a grace period to absorb delayed OS events).
     */
    private fun isSelfUpdating(): Boolean {
        if (cacheDirSelfUpdates.get() > 0) return true
        // Grace period to absorb delayed file watcher events delivered after the self-update ends.
        // WatchService polls every 1s, and OS event delivery can be delayed further on Windows.
        val ts = selfUpdateEndTimestamp.get()
        return ts != 0L && System.currentTimeMillis() - ts < SELF_UPDATE_GRACE_PERIOD_MS
    }

    companion object {
        internal const val SELF_UPDATE_GRACE_PERIOD_MS = 2000L
        private const val DEVKIT_RECOVERY_PERIOD_NANOS = 1_000_000_000L
    }

    /**
     * Processes one event from the watch service.
     * Returns true if an event was processed, false if poll timed out.
     */
    suspend fun processOneEvent(): Boolean {
        val service = watchService
        if (service == null) {
            // No watch service available (failed to initialize or not yet initialized).
            // Sleep to avoid busy-spinning the caller's `while (true) { processOneEvent() }` loop.
            delay(1000)
            return false
        }

        recoverDevKitDirWatches()

        val key = try {
            withContext(Dispatchers.IO) {
                service.poll(pollTimeoutMillis(), TimeUnit.MILLISECONDS)
            }
        } catch (_: ClosedWatchServiceException) {
            // The service was closed concurrently (e.g. reset() during a state clear).
            // Sleep before returning so the caller's `while (true)` loop does not busy-spin
            // until reset() finishes nulling the field; the next iteration then picks up the
            // freshly created service (or null -> delay again).
            delay(1000)
            return false
        } ?: return false

        // WatchKey.watchable() may return a different Path type (e.g. UnixPath)
        // than what we stored (e.g. MultiRoutingFsPath), so look up by string
        val rawPath = key.watchable() as? Path
        val path = rawPath?.let { findWatchedPath(it) } ?: rawPath

        if (!key.isValid || path == null) {
            val currentKey = path?.let { watchedDirToKey[it] }
            if (currentKey != null && currentKey !== key && currentKey.isValid) {
                // a stale key of a directory that was deleted and is already watched again
                return true
            }

            val root = path?.let { watchedDirToRoot[it] }
            deregisterWatchedDir(path)
            if (root != null && isDevKitRoot(root)) {
                // The directory is gone, e.g. deleted by a rebuild. It stays a dev kit root:
                // the watch is restored by its parent or the periodic recovery check.
                registeredRoots.remove(root)
            } else if (root != null && devKitParentRoots.remove(root)) {
                logger.debug("File watcher: lost the parent of a dev kit dir $path")
            } else if (root != null && !isLocalRepoRoot(root)) {
                if (!isSelfUpdating()) {
                    logger.debug("File watcher: invalid key for cache dir $path, triggering external change")
                    callback.onCacheDirExternalChange()
                } else {
                    logger.debug("File watcher: invalid key for cache dir $path suppressed (self-updating)")
                }
            }
            return true
        }

        val root = watchedDirToRoot[path]
        if (root == null) {
            key.pollEvents()
            key.cancel()
            return true
        }

        val events = key.pollEvents()
        val isDevKitDir = isDevKitRoot(root)
        val isDevKitParent = !isDevKitDir && devKitParentRoots.contains(root)
        val isCacheDir = !isLocalRepoRoot(root) && !isDevKitDir && !isDevKitParent

        for (event in events) {
            val contextName = (event.context() as? Path) ?: continue
            val resolved = path.resolve(contextName)

            // a polling watch service reports a directory that was deleted and created again as modified
            if (event.kind() != StandardWatchEventKinds.ENTRY_DELETE && isDevKitRoot(resolved)) {
                restoreDevKitDirWatch(resolved)
                continue
            }

            when (event.kind()) {
                StandardWatchEventKinds.ENTRY_CREATE -> {
                    if (!isDevKitDir && !isDevKitParent && Files.isDirectory(resolved)) {
                        registerSubdirectoriesWatch(resolved, root)
                    }
                }

                StandardWatchEventKinds.ENTRY_DELETE -> {
                    if (isCacheDir) {
                        if (!isSelfUpdating()) {
                            logger.debug("File watcher: cache dir DELETE event for $contextName, triggering external change")
                            callback.onCacheDirExternalChange()
                        } else {
                            logger.debug("File watcher: cache dir DELETE event for $contextName suppressed (self-updating)")
                        }
                        key.reset()
                        return true
                    }
                    watchedDirToRoot.keys.filter { it.startsWith(resolved) }.forEach { removedPath ->
                        watchedDirToRoot.remove(removedPath)
                        watchedDirToKey.remove(removedPath)?.cancel()
                    }
                }
            }
        }

        if (events.isEmpty()) {
            key.reset()
            return true
        }

        if (isDevKitParent) {
            // only the dev kit dirs are of interest there, and they are handled above
        } else if (isDevKitDir) {
            callback.onDevKitDirChange(root)
        } else if (!isCacheDir) {
            callback.onLocalRepoChange(root)
        } else {
            if (!isSelfUpdating()) {
                logger.debug("File watcher detected external changes in cache dir: ${events.map { "${it.kind()}: ${it.context()}" }}")
                callback.onCacheDirExternalChange()
            } else {
                logger.debug("File watcher: cache dir events suppressed (self-updating): ${events.map { "${it.kind()}: ${it.context()}" }}")
            }
        }
        key.reset()
        return true
    }

    fun cancelAllWatchKeys() {
        watchedDirToKey.values.forEach { it.cancel() }
        watchedDirToKey.clear()
        watchedDirToRoot.clear()
        registeredRoots.clear()
    }

    suspend fun reset() {
        withContext(Dispatchers.IO) {
            resetBlocking()
        }
    }

    /**
     * Same as [reset], for the callers that can't suspend.
     *
     * [around] runs when no registration is in progress and calls the reset itself.
     * A caller uses it to take its own lock after that wait and to clear its state together with the watches.
     */
    fun resetBlocking(around: (reset: () -> Unit) -> Unit = { reset -> reset() }) {
        resetLock.write {
            around {
                cancelAllWatchKeys()
                localRepoRoots.clear()
                devKitRoots.clear()
                devKitParentRoots.clear()
                lastDevKitRecoveryNanos.set(0)
                watchService?.let { service ->
                    runCatching { service.close() }
                }
                watchService = null
                watchServiceUnavailable = false
            }
        }
    }

    override fun close() {
        closed = true
        cancelAllWatchKeys()
        localRepoRoots.clear()
        devKitRoots.clear()
        devKitParentRoots.clear()
        lastDevKitRecoveryNanos.set(0)
        watchService?.let { service ->
            runCatchingExceptCancellation { service.close() }
        }
        watchService = null
    }

    private fun registerDirectoryTreeWatch(root: Path) {
        if (!registeredRoots.add(root)) return
        if (!root.exists()) {
            registeredRoots.remove(root)
            return
        }
        runCatching { registerSubtreeWatch(root, root) }
    }

    private suspend fun registerSubdirectoriesWatch(dir: Path, root: Path) {
        runCatchingExceptCancellation {
            withContext(Dispatchers.IO) {
                registerSubtreeWatch(dir, root)
            }
        }
    }

    @OptIn(ExperimentalPathApi::class)
    private fun registerSubtreeWatch(dir: Path, root: Path) {
        dir.walk(PathWalkOption.INCLUDE_DIRECTORIES).filter {
            it.isDirectory()
        }.forEach { subdir ->
            registerDirectoryWatch(subdir, root)
        }
    }

    private fun registerDirectoryWatch(dir: Path, root: Path) {
        if (watchedDirToRoot.putIfAbsent(dir, root) == null) {
            val key = dir.registerSafe(
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_MODIFY,
                StandardWatchEventKinds.ENTRY_DELETE,
            )
            if (key != null) {
                watchedDirToKey[dir] = key
            }
        }
    }

    private suspend fun recoverDevKitDirWatches() {
        if (devKitRoots.isEmpty()) return

        // Event bursts must not turn recovery into repeated filesystem checks.
        val now = System.nanoTime()
        val previous = lastDevKitRecoveryNanos.get()
        if (previous != 0L && now - previous < DEVKIT_RECOVERY_PERIOD_NANOS) return
        if (!lastDevKitRecoveryNanos.compareAndSet(previous, now)) return

        // Healthy watches need only an in-memory check, with no IO dispatch or directory scan.
        if (devKitRoots.none { watchedDirToKey[it]?.isValid != true }) return

        withRegistration {
            devKitRegistrationLock.withLock {
                devKitRoots.forEach { restoreDevKitDirWatch(it) }
            }
        }
    }

    private fun pollTimeoutMillis(): Long {
        val previous = lastDevKitRecoveryNanos.get()
        if (devKitRoots.isEmpty() || previous == 0L) return 1000L

        // A quiet watch service must not delay recovery after an event burst.
        val remaining = (DEVKIT_RECOVERY_PERIOD_NANOS - (System.nanoTime() - previous))
            .coerceIn(0L, DEVKIT_RECOVERY_PERIOD_NANOS)
        return TimeUnit.NANOSECONDS.toMillis(remaining + 999_999L)
    }

    private fun registerDevKitParentWatch(dir: Path) {
        val parent = dir.parent ?: return
        if (watchedDirToRoot.containsKey(parent)) {
            // Preserve a parent already watched as part of a local repo or the cache.
            if (parent !in devKitParentRoots || watchedDirToKey[parent]?.isValid == true) return
            deregisterWatchedDir(parent)
        }

        devKitParentRoots.add(parent)
        registerDirectoryWatch(parent, parent)
    }

    /**
     * Watches a dev kit dir that was deleted and is created again.
     */
    private fun restoreDevKitDirWatch(dir: Path) {
        if (watchedDirToKey[dir]?.isValid == true || !Files.isDirectory(dir)) {
            return
        }

        logger.debug("File watcher: dev kit dir is back $dir")
        deregisterWatchedDir(dir)

        val repoRoot = localRepoRoots.find { it != dir && dir.startsWith(it) && watchedDirToRoot[it] == it }
        if (repoRoot != null) {
            // The directory stays a part of its local repo, so the changes there are still reported for the repo.
            runCatching { registerSubtreeWatch(dir, repoRoot) }
            if (watchedDirToKey[dir]?.isValid != true) return

            callback.onDevKitDirChange(dir)
            return
        }

        registeredRoots.add(dir)
        registerDirectoryWatch(dir, dir)
        if (watchedDirToKey[dir]?.isValid != true) return
        registerDevKitParentWatch(dir)

        // the jar could be created before the directory is watched again
        callback.onDevKitDirChange(dir)
    }

    /**
     * WatchKey.watchable() may return a different Path type than what was stored
     * in watchedDirToRoot (e.g. sun.nio.fs.UnixPath vs MultiRoutingFsPath).
     * Look up by string path to find the matching stored key.
     */
    private fun findWatchedPath(rawPath: Path): Path? {
        // Fast path: direct lookup works when Path types match
        if (watchedDirToRoot.containsKey(rawPath)) return rawPath
        // Slow path: match by string representation
        val pathStr = rawPath.invariantSeparatorsPathString
        return watchedDirToRoot.keys.find { it.invariantSeparatorsPathString == pathStr }
    }

    private fun isLocalRepoRoot(root: Path): Boolean {
        return localRepoRoots.contains(root)
    }

    private fun isDevKitRoot(root: Path): Boolean {
        return devKitRoots.contains(root)
    }

    private fun deregisterWatchedDir(dir: Path?) {
        if (dir != null) {
            watchedDirToRoot.remove(dir)
            watchedDirToKey.remove(dir)?.cancel()
        }
    }

    @Suppress("SameParameterValue")
    private fun Watchable.registerSafe(vararg events: WatchEvent.Kind<*>): WatchKey? {
        val service = watchService ?: return null
        return try {
            register(service, *events)
        } catch (e: Exception) {
            logger.warn("Failed to register watch key for $this", e)
            null
        }
    }
}
