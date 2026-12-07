package dev.tvlink.phone

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import android.util.Log

/** Audio-only Android 16 AppContext; existing display/input Context remains untouched. */
internal object ShellAudioAppContext {
    fun create(shellResourceContext: Context): Context {
        val impl = Class.forName("android.app.ContextImpl")
        val loadedType = Class.forName("android.app.LoadedApk")
        val threadType = Class.forName("android.app.ActivityThread")
        check(impl.isInstance(shellResourceContext)) { "UNSUPPORTED_AUDIO_CONTEXT_TYPE" }
        // Read the actual LoadedApk and owning thread. Do not write either object or global state.
        val loaded = impl.getDeclaredField("mPackageInfo").apply { isAccessible = true }.get(shellResourceContext)
        check(loadedType.isInstance(loaded)) { "UNSUPPORTED_AUDIO_LOADED_APK" }
        val info = loadedType.getMethod("getApplicationInfo").invoke(loaded) as ApplicationInfo
        val uid = Process.myUid()
        val loadedCode = AudioAppContextIdentity.loadedRejection(uid, info.uid, info.packageName)
        Log.i("TvLinkAudio", "stage=1 appContextLoadedReject=$loadedCode loadedUidMatch=${if(info.uid == uid) 1 else 0} loadedShell=${if(info.packageName == "com.android.shell") 1 else 0}")
        check(loadedCode == 0) { "UNSUPPORTED_AUDIO_LOADED_IDENTITY_$loadedCode" }
        val thread = impl.getDeclaredField("mMainThread").apply { isAccessible = true }.get(shellResourceContext)
        check(threadType.isInstance(thread)) { "UNSUPPORTED_AUDIO_CONTEXT_THREAD" }
        // Exact two-argument factory: container=null, no arbitrary opPackageName argument.
        val context = impl.getDeclaredMethod("createAppContext", threadType, loadedType)
            .apply { isAccessible = true }.invoke(null, thread, loaded) as Context
        check(context !== shellResourceContext) { "UNSUPPORTED_AUDIO_CONTEXT_NOT_INDEPENDENT" }
        val attribution = context.attributionSource
        val app = context.applicationInfo
        val pmUid = context.packageManager.getPackageUid("com.android.shell", 0)
        val code = AudioAppContextIdentity.contextRejection(uid, app.uid, pmUid, app.packageName,
            context.packageName, context.opPackageName, attribution.uid, attribution.packageName)
        Log.i("TvLinkAudio", "stage=1 appContextReject=$code appUidMatch=${if(app.uid == uid) 1 else 0} pmUidMatch=${if(pmUid == uid) 1 else 0} appShell=${if(app.packageName == "com.android.shell") 1 else 0} contextShell=${if(context.packageName == "com.android.shell") 1 else 0} opShell=${if(context.opPackageName == "com.android.shell") 1 else 0} attributionUidMatch=${if(attribution.uid == uid) 1 else 0} attributionShell=${if(attribution.packageName == "com.android.shell") 1 else 0}")
        check(code == 0) { "UNSUPPORTED_AUDIO_APP_CONTEXT_IDENTITY_$code" }
        return context
    }
}
