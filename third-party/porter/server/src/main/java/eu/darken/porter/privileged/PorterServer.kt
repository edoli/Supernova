// Supernova adaptation of PorterServer.kt. Single manager, no client discovery,
// arbitrary command dispatch, permission grants or privileged third-party services.
package eu.darken.porter.privileged

import android.app.ActivityThread
import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import com.supernova.agent.BuildConfig
import com.supernova.agent.IPorterSession
import com.supernova.agent.SessionContract
import com.supernova.agent.VirtualAppDisplay
import eu.darken.porter.starter.util.IContentProviderCompat
import rikka.hidden.compat.ActivityManagerApis
import kotlin.system.exitProcess

class PorterServer private constructor(
    private val shell: Context,
    private val managerUid: Int
) : IPorterSession.Stub() {
    private val preview = VirtualAppDisplay(shell)

    private fun enforceManager() {
        check(Binder.getCallingUid() == managerUid) { "Unrecognized manager" }
    }

    override fun getServerUid(): Int {
        enforceManager()
        return Process.myUid()
    }

    override fun stop() {
        enforceManager()
        asShell { preview.release() }
        exitProcess(0)
    }

    override fun openPreview(activity: ComponentName, output: Surface): Int {
        try {
            enforceManager()
            return asShell { preview.open(activity, output) }
        } finally {
            // This process owns the parcelled Surface reference, not the client's texture.
            output.release()
        }
    }

    override fun closePreview(displayId: Int) {
        enforceManager()
        asShell { preview.close(displayId) }
    }

    private inline fun <T> asShell(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized
    override fun testDisplay(): Int {
        enforceManager()
        val token = Binder.clearCallingIdentity()
        try {
            val displays = shell.getSystemService(DisplayManager::class.java)
            // Private, blank surface. No mirroring, input injection or app launches.
            ImageReader.newInstance(480, 800, PixelFormat.RGBA_8888, 2).use { reader ->
                val display = checkNotNull(displays.createVirtualDisplay(
                    "Supernova Agent test", 480, 800, 240, reader.surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                ))
                val id = try {
                    display.display.displayId.also { check(it > 0 && displays.getDisplay(it) != null) }
                } finally {
                    display.release()
                }
                repeat(40) {
                    if (displays.getDisplay(id) == null) {
                        Log.i(TAG, "Created and released virtual display $id")
                        return id
                    }
                    Thread.sleep(25)
                }
                error("Display still present")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Virtual display check failed", e)
            return -1
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    // Porter manager delivery. Passing a null token gives the provider a counted reference.
    private fun sendBinderToManager(): IBinder? {
        val name = SessionContract.AUTHORITY
        val provider = ActivityManagerApis.getContentProviderExternal(name, 0, null, name) ?: return null
        try {
            val extras = Bundle().apply { putBinder(SessionContract.BINDER, this@PorterServer) }
            return IContentProviderCompat.call(provider, null, "com.android.shell", name,
                SessionContract.DELIVER, null, extras)?.getBinder(SessionContract.LIFETIME)
        } finally {
            ActivityManagerApis.removeContentProviderExternal(name, null)
        }
    }

    companion object {
        private const val TAG = "SupernovaPorter"

        @JvmStatic
        fun main(args: Array<String>) {
            try {
                check(Process.myUid() == SessionContract.SHELL_UID)
                Looper.prepareMainLooper()
                val system: Context = ActivityThread.systemMain().systemContext
                val shell = system.createPackageContext("com.android.shell", 0)
                val pm = shell.packageManager
                val manager = pm.getApplicationInfo(BuildConfig.APPLICATION_ID, 0)
                // The installed manager must be the exact APK from which this process runs.
                check(manager.sourceDir == System.getenv("CLASSPATH"))
                check(pm.resolveContentProvider(SessionContract.AUTHORITY, 0)?.packageName == manager.packageName)
                val service = PorterServer(shell, manager.uid)
                val owner = checkNotNull(service.sendBinderToManager())
                owner.linkToDeath({ exitProcess(0) }, 0)
                Log.i(TAG, "Connected to Agent as uid ${Process.myUid()}")
                Looper.loop()
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot start Porter session", t)
                exitProcess(1)
            }
        }
    }
}
