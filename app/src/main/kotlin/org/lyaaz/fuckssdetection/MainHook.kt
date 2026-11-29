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
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.io.File

class MainHook : XposedModule() {

    companion object {
        private const val TAG = "FuckSSDetection"
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        hookAndroidSystem(param.classLoader)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage() || param.packageName == "android") return
        hookAppProcesses(param)
    }

    private fun hookAndroidSystem(classLoader: ClassLoader) {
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
                hook(method).intercept { _ ->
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
                hook(method).intercept { _ ->
                    log(Log.INFO, TAG, "Prevent screen recording detection from uid: ${Binder.getCallingUid()}")
                    false
                }
            }.onFailure {
                val level = if (it is ClassNotFoundException || it is NoSuchMethodException) Log.WARN else Log.ERROR
                log(level, TAG, "Could not hook ScreenRecordingCallbackController.register", it)
            }
        }
    }

    private fun hookAppProcesses(param: PackageReadyParam) {
        val classLoader = param.classLoader

        // Hook FileObserver
        runCatching {
            val fileObserverClass = Class.forName("android.os.FileObserver", false, classLoader)
            for (constructor in fileObserverClass.declaredConstructors) {
                hook(constructor).intercept { chain ->
                    if (chain.args.isNotEmpty()) {
                        val arg = chain.args[0]
                        val newArgs = chain.args.toTypedArray()
                        when {
                            arg is String && isScreenshotPath(arg) -> {
                                newArgs[0] = "/dev/null"
                                chain.proceed(newArgs)
                                return@intercept null
                            }
                            arg is File && isScreenshotPath(arg.absolutePath) -> {
                                newArgs[0] = File("/dev/null")
                                chain.proceed(newArgs)
                                return@intercept null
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
                                return@intercept null
                            }
                        }
                    }
                    chain.proceed()
                    null
                }
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook FileObserver in ${param.packageName}", it)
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
            hook(dispatchMethod).intercept { chain ->
                val uris = chain.getArg(1) as? Collection<*>
                if (uris.isNullOrEmpty() || uris.none { it is Uri && isMediaUri(it) }) {
                    chain.proceed()
                    return@intercept null
                }

                val context = currentAppMethod.invoke(null) as? Application
                if (context == null) {
                    chain.proceed()
                    return@intercept null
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
            log(Log.ERROR, TAG, "Failed to hook ContentObserver in ${param.packageName}", it)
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
