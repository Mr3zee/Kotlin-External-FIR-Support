package com.github.mr3zee.kefs

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

class KefsDevKitStorageTest : BasePlatformTestCase() {
    fun testInitiallyIncompleteJarIsRetriedByWatcher(): Unit = runBlocking {
        checkIncompleteJarRetry(useWatcher = true)
    }

    fun testInitiallyIncompleteJarIsRetriedByUpdate(): Unit = runBlocking {
        checkIncompleteJarRetry(useWatcher = false)
    }

    fun testCompleteJarIsLoadedByFirstProviderCall(): Unit = runBlocking {
        withStorage { storage, tempDir ->
            val pluginId = "test.kefs.sync"
            val source = Files.createDirectories(tempDir.resolve("libs")).resolve("plugin.jar")
            val bytes = devKitJarBytes(pluginId)
            Files.write(source, bytes)

            // The very first call gives the jar, with nothing left to a background job.
            val path = (storage.getDevKitPluginPath(source) as DevKitLookup.Found).path
            assertNotNull(path)
            assertTrue(path!!.startsWith(tempDir.resolve("cache")))
            assertTrue(bytes.contentEquals(Files.readAllBytes(path)))
            assertTrue(devKitJobs(storage).isEmpty())

            // Exception monitoring is set up before the call returns.
            // The map is read directly: lookFor() creates the storage of the project, with the real cache dir.
            val reporter = project.service<KefsExceptionReporter>()
            val stackTraceMap = KefsExceptionReporter::class.java.getDeclaredField("stackTraceMap")
                .apply { isAccessible = true }.get(reporter) as Map<*, *>
            val analyzed = stackTraceMap.filterKeys { (it as JarId).pluginName == pluginId }.values.single()
            assertEquals(setOf("test.Registrar"), analyzed)

            // the same answer for the same jar
            assertEquals(path, (storage.getDevKitPluginPath(source) as DevKitLookup.Found).path)

            // Hot-reload is set up before the call returns too: no provider call is needed to notice the rebuild.
            val rebuilt = devKitJarBytes(pluginId, "test/Other.class")
            Files.write(source, rebuilt)
            // a polling watch service compares only the modification time, which can have a low resolution
            Files.setLastModifiedTime(source, FileTime.fromMillis(System.currentTimeMillis() + 2000))
            awaitCondition { storage.requestDiscovery().any { it.pluginName == pluginId && it.jar != path } }
            val reloaded = storage.requestDiscovery().single { it.pluginName == pluginId }
            assertTrue(rebuilt.contentEquals(Files.readAllBytes(reloaded.jar)))
        }
    }

    fun testUnsupportedJarIsNotProvided(): Unit = runBlocking {
        withStorage { storage, tempDir ->
            val source = Files.createDirectories(tempDir.resolve("libs")).resolve("plugin.jar")
            Files.write(source, devKitJarBytes("test.kefs.unsupported", sinceBuild = "999.1"))

            assertNull((storage.getDevKitPluginPath(source) as DevKitLookup.Found).path)
            assertTrue(devKitJobs(storage).isEmpty())
            assertTrue(storage.requestDiscovery().none { it.pluginName == "test.kefs.unsupported" })
            assertNotNull(
                storage.getFailedToFetchMessageFor(
                    "test.kefs.unsupported",
                    "plugin",
                    KefsDevKit.UNKNOWN_VERSION.requested(),
                )
            )
        }
    }

    private fun devKitJobs(storage: KefsStorage): Map<*, *> {
        return KefsStorage::class.java.getDeclaredField("devKitJobs")
            .apply { isAccessible = true }.get(storage) as Map<*, *>
    }

    @OptIn(ExperimentalPathApi::class)
    private suspend fun withStorage(body: suspend (KefsStorage, Path) -> Unit) {
        val tempDir = Files.createTempDirectory("kefs-devkit-storage-test")
        val parentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storage = KefsStorage(project, parentScope)
            // Keep the cached test jar out of the user's KEFS cache.
            KefsStorage::class.java.getDeclaredField("cacheDirPath").apply { isAccessible = true }
                .set(storage, tempDir.resolve("cache"))

            body(storage, tempDir)
        } finally {
            parentScope.coroutineContext.job.cancelAndJoin()
            tempDir.deleteRecursively()
        }
    }

    private suspend fun checkIncompleteJarRetry(useWatcher: Boolean) {
        withStorage { storage, tempDir ->
            val source = Files.createDirectories(tempDir.resolve("libs")).resolve("plugin.jar")
            val bytes = devKitJarBytes("test.kefs.retry")
            Files.write(source, bytes.copyOf(bytes.size / 2))
            assertEquals(DevKitDetection.Incomplete, KefsDevKit.inspect(source))
            assertTrue(storage.getDevKitPluginPath(source) is DevKitLookup.NotDevKit)

            val jobs = devKitJobs(storage)
            awaitCondition { jobs.isEmpty() }
            assertTrue(storage.requestDiscovery().isEmpty())

            if (!useWatcher) {
                storage.fileWatcher.reset()
            }
            Files.write(source, bytes)
            if (!useWatcher) {
                storage.runActualization()
            }

            // No second provider call: the watcher or Update must discover the completed jar.
            awaitCondition { storage.requestDiscovery().any { it.pluginName == "test.kefs.retry" } }
            val discovery = storage.requestDiscovery().single { it.pluginName == "test.kefs.retry" }
            assertTrue(discovery.jar.startsWith(tempDir.resolve("cache")))
            assertTrue(bytes.contentEquals(Files.readAllBytes(discovery.jar)))
        }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(30000) {
            while (!condition()) {
                delay(100)
            }
        }
    }

    private fun devKitJarBytes(
        pluginId: String,
        vararg extraEntries: String,
        sinceBuild: String = ApplicationInfo.getInstance().build.asString(),
    ): ByteArray {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes.putValue(KefsDevKit.SINCE_BUILD_ATTRIBUTE, sinceBuild)
        }
        val bytes = ByteArrayOutputStream()
        JarOutputStream(bytes, manifest).use { jar ->
            jar.putNextEntry(ZipEntry("META-INF/kotlin/plugin/$pluginId/versions/2.0.0/test/Registrar.class"))
            jar.closeEntry()
            extraEntries.forEach {
                jar.putNextEntry(ZipEntry(it))
                jar.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
