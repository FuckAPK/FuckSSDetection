package org.lyaaz.fuckssdetection

import android.annotation.SuppressLint
import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.io.File
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class MainHook : XposedModule() {

    companion object {
        private const val TAG = "FuckSSDetection"
        private const val KEY_SYSTEM_SERVER_CLASS_LOADER = "systemServerClassLoader"
        private const val KEY_HOOKED_APP_PACKAGE = "hookedAppPackage"
        private const val KEY_HOOKED_APP_CLASS_LOADER = "hookedAppClassLoader"
        private const val HOOK_ID_SCREEN_CAPTURE_OBSERVER = "register_screen_capture_observer"
        private const val HOOK_ID_SCREEN_RECORDING_CALLBACK = "screen_recording_callback_register"
        private const val HOOK_ID_FILE_OBSERVER_CTOR_PREFIX = "file_observer_ctor:"
        private const val HOOK_ID_CONTENT_OBSERVER_DISPATCH = "content_observer_dispatch_change"
        private const val URI_CACHE_TTL_MS = 1000L
        private const val URI_CACHE_MAX_SIZE = 64
        private const val COLLECTION_RECENCY_SECONDS = 10L
    }

    @Volatile
    private var isSystemServer: Boolean = false

    @Volatile
    private var systemServerClassLoader: ClassLoader? = null

    @Volatile
    private var hookedAppPackageName: String? = null

    @Volatile
    private var hookedAppClassLoader: ClassLoader? = null

    private val uriVerdictCache = ConcurrentHashMap<Uri, Long>()

    private val supportsHotReload: Boolean
        get() = apiVersion >= XposedInterface.API_102

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        isSystemServer = param.isSystemServer
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (!isSystemServer) return
        systemServerClassLoader = param.classLoader
        hookAndroidSystem(param.classLoader, registry = null)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage() || param.packageName == "android") return
        hookedAppPackageName = param.packageName
        hookedAppClassLoader = param.classLoader
        hookAppProcesses(param.packageName, param.classLoader, registry = null)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        if (!supportsHotReload) return false
        uriVerdictCache.clear()
        val state = HashMap<String, Any?>(3)
        state[KEY_SYSTEM_SERVER_CLASS_LOADER] = systemServerClassLoader
        state[KEY_HOOKED_APP_PACKAGE] = hookedAppPackageName
        state[KEY_HOOKED_APP_CLASS_LOADER] = hookedAppClassLoader
        param.setSavedInstanceState(state)
        log(Log.INFO, TAG, "Preparing hot reload (isSystemServer=$isSystemServer)")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        isSystemServer = param.isSystemServer
        if (!supportsHotReload) return
        val state = param.savedInstanceState as? Map<*, *>
        systemServerClassLoader = state?.get(KEY_SYSTEM_SERVER_CLASS_LOADER) as? ClassLoader
        hookedAppPackageName = state?.get(KEY_HOOKED_APP_PACKAGE) as? String
        hookedAppClassLoader = state?.get(KEY_HOOKED_APP_CLASS_LOADER) as? ClassLoader

        val registry = HotReloadRegistry(param.oldHookHandles)
        val sysClassLoader = systemServerClassLoader
        if (isSystemServer && sysClassLoader != null) {
            hookAndroidSystem(sysClassLoader, registry)
        }
        val appPackage = hookedAppPackageName
        val appClassLoader = hookedAppClassLoader
        if (appPackage != null && appClassLoader != null) {
            hookAppProcesses(appPackage, appClassLoader, registry)
        }
        registry.unhookRemaining(this)
    }

    private fun hookAndroidSystem(classLoader: ClassLoader, registry: HotReloadRegistry?) {
        // Screenshot observation is available from Android 14.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val atmsClass = Class.forName(
                    "com.android.server.wm.ActivityTaskManagerService",
                    false, classLoader
                )
                val observerClass = Class.forName(
                    "android.app.IScreenCaptureObserver",
                    false, classLoader
                )
                val method = atmsClass.getDeclaredMethod(
                    "registerScreenCaptureObserver",
                    IBinder::class.java,
                    observerClass
                )
                if (method.returnType != Void.TYPE) {
                    log(Log.WARN, TAG, "Skipping unknown registerScreenCaptureObserver signature")
                    return@runCatching
                }
                installHook(HOOK_ID_SCREEN_CAPTURE_OBSERVER, method, registry) { _ ->
                    // Do not resolve ActivityRecord outside ATMS's global lock merely for logging.
                    log(Log.INFO, TAG, "Prevent screenshot detection register from uid: ${Binder.getCallingUid()}")
                    null
                }
            }.onFailure {
                val level = if (it is ClassNotFoundException || it is NoSuchMethodException) Log.WARN else Log.ERROR
                log(level, TAG, "Could not hook registerScreenCaptureObserver", it)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching {
                val srccClass = Class.forName(
                    "com.android.server.wm.ScreenRecordingCallbackController",
                    false, classLoader
                )
                val callbackClass = Class.forName(
                    "android.window.IScreenRecordingCallback",
                    false, classLoader
                )
                val method = srccClass.getDeclaredMethod("register", callbackClass)
                if (method.returnType != Boolean::class.javaPrimitiveType) {
                    log(Log.WARN, TAG, "Skipping unknown ScreenRecordingCallbackController.register signature")
                    return@runCatching
                }
                installHook(HOOK_ID_SCREEN_RECORDING_CALLBACK, method, registry) { _ ->
                    log(Log.INFO, TAG, "Prevent screen recording detection from uid: ${Binder.getCallingUid()}")
                    false
                }
                // ScreenRecordingCallbackController.register is a single-callsite package-private
                // method invoked by WindowManagerService.registerScreenRecordingCallback.
                runCatching {
                    val wmsClass = Class.forName(
                        "com.android.server.wm.WindowManagerService",
                        false, classLoader
                    )
                    val caller = wmsClass.getDeclaredMethod("registerScreenRecordingCallback", callbackClass)
                    deoptimize(caller)
                }
            }.onFailure {
                val level = if (it is ClassNotFoundException || it is NoSuchMethodException) Log.WARN else Log.ERROR
                log(level, TAG, "Could not hook ScreenRecordingCallbackController.register", it)
            }
        }
    }

    @SuppressLint("BlockedPrivateApi")
    private fun hookAppProcesses(
        packageName: String,
        classLoader: ClassLoader,
        registry: HotReloadRegistry?
    ) {
        // Hook FileObserver terminal constructor FileObserver(List<File>, int) and deoptimize forwarding overloads.
        runCatching {
            val fileObserverClass = Class.forName("android.os.FileObserver", false, classLoader)
            val terminalCtor = runCatching {
                fileObserverClass.getDeclaredConstructor(List::class.java, Int::class.javaPrimitiveType)
            }.getOrNull()
            val ctorsToHook = if (terminalCtor != null) {
                for (ctor in fileObserverClass.declaredConstructors) {
                    if (ctor != terminalCtor) {
                        runCatching { deoptimize(ctor) }
                    }
                }
                listOf(terminalCtor)
            } else {
                fileObserverClass.declaredConstructors.toList()
            }
            for (constructor in ctorsToHook) {
                val ctorId = "$HOOK_ID_FILE_OBSERVER_CTOR_PREFIX${constructor.parameterTypes.joinToString(",") { it.name }}"
                installHook(ctorId, constructor, registry) { chain ->
                    val args = chain.args
                    if (args.isNotEmpty()) {
                        val arg = args[0]
                        when {
                            arg is String && isScreenshotPath(arg) -> {
                                val newArgs = args.toTypedArray()
                                newArgs[0] = "/dev/null"
                                chain.proceed(newArgs)
                                return@installHook null
                            }
                            arg is File && isScreenshotPath(arg.absolutePath) -> {
                                val newArgs = args.toTypedArray()
                                newArgs[0] = File("/dev/null")
                                chain.proceed(newArgs)
                                return@installHook null
                            }
                            arg is List<*> && arg.any { it is File && isScreenshotPath(it.absolutePath) } -> {
                                val newArgs = args.toTypedArray()
                                newArgs[0] = arg.map { item ->
                                    if (item is File && isScreenshotPath(item.absolutePath)) {
                                        File("/dev/null")
                                    } else {
                                        item
                                    }
                                }
                                chain.proceed(newArgs)
                                return@installHook null
                            }
                        }
                    }
                    chain.proceed()
                    null
                }
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook FileObserver in $packageName", it)
        }

        // Hook ContentObserver terminal dispatchChange(boolean, Collection<Uri>, int, int).
        // Transport.onChangeEtc invokes this 4-arg hidden overload directly, bypassing the 3-arg overload.
        runCatching {
            val contentObserverClass =
                Class.forName("android.database.ContentObserver", false, classLoader)
            val currentAppMethod = runCatching {
                Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication")
            }.getOrNull()
            val dispatchMethod4 = runCatching {
                contentObserverClass.getDeclaredMethod(
                    "dispatchChange",
                    Boolean::class.javaPrimitiveType,
                    Collection::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            val dispatchMethod3 = runCatching {
                contentObserverClass.getDeclaredMethod(
                    "dispatchChange",
                    Boolean::class.javaPrimitiveType,
                    Collection::class.java,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            val targetDispatch = dispatchMethod4 ?: dispatchMethod3
                ?: throw NoSuchMethodException("ContentObserver.dispatchChange")

            installHook(HOOK_ID_CONTENT_OBSERVER_DISPATCH, targetDispatch, registry) { chain ->
                val uris = chain.getArg(1) as? Collection<*>
                if (uris.isNullOrEmpty() || uris.none { it is Uri && isMediaUri(it) }) {
                    chain.proceed()
                    return@installHook null
                }

                val context = runCatching { currentAppMethod?.invoke(null) as? Application }.getOrNull()
                if (context == null) {
                    chain.proceed()
                    return@installHook null
                }

                var filtered = false
                val remaining = ArrayList<Any?>(uris.size)
                for (item in uris) {
                    if (item is Uri && isMediaUri(item) && isScreenshotUriCached(context, item)) {
                        filtered = true
                    } else {
                        remaining.add(item)
                    }
                }

                when {
                    !filtered -> chain.proceed()
                    remaining.isNotEmpty() -> {
                        val newArgs = chain.args.toTypedArray()
                        newArgs[1] = remaining
                        chain.proceed(newArgs)
                    }
                }
                null
            }

            if (dispatchMethod4 != null) {
                dispatchMethod3?.let { runCatching { deoptimize(it) } }
                runCatching {
                    val transportClass = Class.forName(
                        "android.database.ContentObserver\$Transport",
                        false,
                        classLoader
                    )
                    val onChangeEtc = transportClass.getDeclaredMethod(
                        "onChangeEtc",
                        Boolean::class.javaPrimitiveType,
                        Array<Uri>::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                    deoptimize(onChangeEtc)
                }
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook ContentObserver in $packageName", it)
        }
    }

    private fun installHook(
        id: String,
        executable: Executable,
        registry: HotReloadRegistry?,
        hooker: Hooker
    ): HookHandle {
        if (supportsHotReload && registry != null) {
            val oldHandle = registry.find(id, executable)
            if (oldHandle != null) {
                val replaced = oldHandle.replaceHook(hooker)
                registry.consume(id)
                return replaced
            }
        }
        val builder = hook(executable)
        if (supportsHotReload) {
            builder.setId(id)
        }
        return builder.intercept(hooker)
    }

    private class HotReloadRegistry(oldHandles: List<HookHandle>) {
        private val remainingById = LinkedHashMap<String, HookHandle>()
        private val remainingUnkeyed = ArrayList<HookHandle>()

        init {
            for (handle in oldHandles) {
                val id = runCatching { handle.id }.getOrNull()
                if (!id.isNullOrEmpty() && !remainingById.containsKey(id)) {
                    remainingById[id] = handle
                } else {
                    remainingUnkeyed.add(handle)
                }
            }
        }

        fun find(id: String, executable: Executable): HookHandle? {
            val existing = remainingById[id] ?: return null
            return if (existing.executable == executable) existing else null
        }

        fun consume(id: String) {
            remainingById.remove(id)
        }

        fun unhookRemaining(module: XposedModule) {
            val stale = ArrayList<HookHandle>(remainingById.size + remainingUnkeyed.size)
            stale.addAll(remainingById.values)
            stale.addAll(remainingUnkeyed)
            remainingById.clear()
            remainingUnkeyed.clear()
            for (handle in stale) {
                runCatching {
                    handle.unhook()
                }.onFailure {
                    module.log(Log.WARN, TAG, "Failed to unhook stale handle ${handle.executable}", it)
                }
            }
        }
    }

    private fun isMediaUri(uri: Uri): Boolean =
        uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == MediaStore.AUTHORITY

    private fun isScreenshotUriCached(context: Application, uri: Uri): Boolean {
        val now = SystemClock.uptimeMillis()
        uriVerdictCache[uri]?.let { ts ->
            if (now - ts <= URI_CACHE_TTL_MS) {
                return true
            }
            uriVerdictCache.remove(uri)
        }
        val result = isScreenshotUri(context, uri)
        // Only cache positive verdicts: a newly inserted pending screenshot may briefly return
        // empty/false before IS_PENDING clears, so caching false could miss the follow-up event.
        if (result) {
            if (uriVerdictCache.size >= URI_CACHE_MAX_SIZE) {
                uriVerdictCache.clear()
            }
            uriVerdictCache[uri] = now
        }
        return result
    }

    private fun isScreenshotUri(context: Application, uri: Uri): Boolean {
        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val isSingleRow = uri.lastPathSegment?.toLongOrNull() != null
        return try {
            val queryArgs = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                if (!isSingleRow) {
                    putStringArray(
                        ContentResolver.QUERY_ARG_SORT_COLUMNS,
                        arrayOf(MediaStore.MediaColumns.DATE_ADDED)
                    )
                    putInt(
                        ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                    )
                    putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
                }
            }
            val cursor = context.contentResolver.query(uri, projection, queryArgs, null)
            cursor?.use {
                if (!it.moveToFirst()) return false
                if (!isSingleRow) {
                    val dateAdded = it.getLong(3)
                    val dateModified = it.getLong(4)
                    val latestTs = maxOf(dateAdded, dateModified)
                    if (latestTs > 0L) {
                        val nowSec = System.currentTimeMillis() / 1000L
                        if (abs(nowSec - latestTs) > COLLECTION_RECENCY_SECONDS) {
                            return false
                        }
                    }
                }
                val data = it.getString(0)
                val relativePath = it.getString(1)
                val displayName = it.getString(2)
                (data != null && isScreenshotPath(data)) ||
                    (relativePath != null && isScreenshotPath(relativePath)) ||
                    (displayName != null && isScreenshotPath(displayName))
            } ?: false
        } catch (e: Exception) {
            log(Log.DEBUG, TAG, "ContentObserver query failed", e)
            false
        }
    }

    private fun isScreenshotPath(path: String): Boolean {
        val lowerPath = path.lowercase()
        return lowerPath.contains("screenshot") ||
            lowerPath.contains("screen_shot") ||
            lowerPath.contains("screencap") ||
            lowerPath.contains("screenrecord") ||
            lowerPath.contains("screen_record") ||
            path.contains("截屏") ||
            path.contains("录屏")
    }
}
