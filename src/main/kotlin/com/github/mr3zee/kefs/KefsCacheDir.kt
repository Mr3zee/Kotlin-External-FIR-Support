package com.github.mr3zee.kefs

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.platform.eel.provider.asNioPath
import com.intellij.platform.eel.provider.getEelDescriptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path

/**
 * Resolves the KEFS cache dir in the environment of the project: the local machine, WSL or a container.
 *
 * It is not a part of [KefsStorage], so [KefsCacheDirActivity] resolves the dir without the storage.
 */
@Service(Service.Level.PROJECT)
internal class KefsCacheDirService(private val project: Project) {
    private val lock = Mutex()

    // a failed resolution leaves the path unset, so the next call resolves it again
    @Volatile
    private var path: Path? = null

    @Suppress("UnstableApiUsage", "JetBrainsInternalApiUsage")
    suspend fun get(): Path {
        path?.let { return it }

        return lock.withLock {
            path ?: run {
                val api = vsApi { project.getEelDescriptor().toEelApiVs() }
                val userHome = api.fs.user.home.asNioPath()
                userHome.resolve(KefsStorage.KEFS_STORAGE_DIRECTORY).toAbsolutePath().also { path = it }
            }
        }
    }
}

/**
 * Resolves the cache dir at the project startup, because the resolution can take a long time in a remote environment.
 * A provider call that loads a dev kit jar blocks its thread until the dir is resolved.
 */
internal class KefsCacheDirActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        runCatchingExceptCancellation {
            project.service<KefsCacheDirService>().get()
        }.onFailure { e ->
            thisLogger().debug("Failed to resolve the cache dir at the startup", e)
        }
    }
}
