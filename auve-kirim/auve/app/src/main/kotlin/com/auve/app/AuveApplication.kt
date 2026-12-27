package com.auve.app

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.auve.core.util.AuveCacheManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AuveApplication : Application(), SingletonImageLoader.Factory {

    val appContainer: AuveAppContainer by lazy { AuveAppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        // Prune stale temporary export & motion extraction files off the startup critical path
        CoroutineScope(SupervisorJob() + appContainer.dispatchers.io).launch {
            runCatching { AuveCacheManager.pruneTemporaryCaches(cacheDir) }
        }
    }

    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { appContainer.sharedHttpClient },
                    ),
                )
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, "image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_BYTES)
                    .build()
            }
            .crossfade(true)
            .build()

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            runCatching {
                SingletonImageLoader.get(this).memoryCache?.trimToSize(0L)
            }
        }
    }

    companion object {
        private const val IMAGE_DISK_CACHE_BYTES = 50L * 1024L * 1024L
    }
}
