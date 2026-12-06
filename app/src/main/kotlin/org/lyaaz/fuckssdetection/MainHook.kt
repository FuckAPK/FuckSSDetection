package org.lyaaz.fuckssdetection

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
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
    }

    @Volatile
    private var isSystemServer: Boolean = false

    @Volatile
    private var systemServerClassLoader: ClassLoader? = null

    @Volatile
    private var hookedAppPackageName: String? = null

    @Volatile
    private var hookedAppClassLoader: ClassLoader? = null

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
            }.onFailure {
                val level = if (it is ClassNotFoundException || it is NoSuchMethodException) Log.WARN else Log.ERROR
                log(level, TAG, "Could not hook ScreenRecordingCallbackController.register", it)
            }
        }
    }

    private fun hookAppProcesses(
        packageName: String,
        classLoader: ClassLoader,
        registry: HotReloadRegistry?
    ) {
        // Hook FileObserver
        runCatching {
            val fileObserverClass = Class.forName("android.os.FileObserver", false, classLoader)
            for (constructor in fileObserverClass.declaredConstructors) {
                val ctorId = "$HOOK_ID_FILE_OBSERVER_CTOR_PREFIX${constructor.parameterTypes.joinToString(",") { it.name }}"
                installHook(ctorId, constructor, registry) { chain ->
                    if (chain.args.isNotEmpty()) {
                        val arg = chain.args[0]
                        val newArgs = chain.args.toTypedArray()
                        when {
                            arg is String && isScreenshotPath(arg) -> {
                                newArgs[0] = "/dev/null"
                                chain.proceed(newArgs)
                                return@installHook null
                            }
                            arg is File && isScreenshotPath(arg.absolutePath) -> {
                                newArgs[0] = File("/dev/null")
                                chain.proceed(newArgs)
                                return@installHook null
                            }
                            arg is List<*> -> {
                                val newPaths = arg.map { item ->
                                    if (item is File && isScreenshotPath(item.absolutePath)) {
                                        File("/dev/null")
                                    } else {
                                        item
                                    }
                                }
                                newArgs[0] = newPaths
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

        // Hook ContentObserver terminal dispatchChange(boolean, Collection<Uri>, int)
        runCatching {
            val contentObserverClass =
                Class.forName("android.database.ContentObserver", false, classLoader)
            val currentAppMethod by lazy {
                Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication")
            }
            val dispatchMethod = contentObserverClass.getDeclaredMethod(
                "dispatchChange",
                Boolean::class.javaPrimitiveType,
                Collection::class.java,
                Int::class.javaPrimitiveType
            )
            installHook(HOOK_ID_CONTENT_OBSERVER_DISPATCH, dispatchMethod, registry) { chain ->
                val uris = chain.getArg(1) as? Collection<*>
                if (uris.isNullOrEmpty() || uris.none { it is Uri && isMediaUri(it) }) {
                    chain.proceed()
                    return@installHook null
                }

                val context = currentAppMethod.invoke(null) as? Application
                if (context == null) {
                    chain.proceed()
                    return@installHook null
                }

                var filtered = false
                val remaining = ArrayList<Any?>(uris.size)
                for (item in uris) {
                    if (item is Uri && isMediaUri(item) && isScreenshotUri(context, item)) {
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

    private fun isScreenshotUri(context: Application, uri: Uri): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns.DATA)
        val isSingleRow = uri.lastPathSegment?.toLongOrNull() != null
        return try {
            val cursor = if (isSingleRow) {
                context.contentResolver.query(uri, projection, null, null, null)
            } else {
                val queryArgs = Bundle().apply {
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
                context.contentResolver.query(uri, projection, queryArgs, null)
            }
            cursor?.use {
                if (it.moveToFirst()) {
                    val path = it.getString(0)
                    path != null && isScreenshotPath(path)
                } else {
                    false
                }
            } ?: false
        } catch (e: Exception) {
            log(Log.DEBUG, TAG, "ContentObserver query failed", e)
            false
        }
    }

    private fun isScreenshotPath(path: String): Boolean {
        val lowerPath = path.lowercase()
        return lowerPath.contains("screenshot") ||
                lowerPath.contains("screenrecord") ||
                lowerPath.contains("screen_record")
    }
}
