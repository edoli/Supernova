// Supernova adaptation of PorterServer.kt. Single manager, no client discovery,
// permission grant API or privileged third-party services.
package eu.darken.porter.privileged

import android.app.ActivityThread
import android.content.ComponentName
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import com.supernova.agent.BuildConfig
import com.supernova.agent.IPorterSession
import com.supernova.agent.PorterSystem
import com.supernova.agent.PorterPhone
import com.supernova.agent.PorterTrees
import com.supernova.agent.PorterShell
import com.supernova.agent.IFileCheck
import com.supernova.agent.SharedDisk
import com.supernova.agent.TooManyFiles
import com.supernova.agent.diskForUser
import com.supernova.agent.SessionContract
import com.supernova.agent.VirtualAppDisplay
import eu.darken.porter.starter.util.IContentProviderCompat
import rikka.hidden.compat.ActivityManagerApis
import org.json.JSONObject
import kotlin.system.exitProcess

class PorterServer private constructor(
    private val shell: Context,
    private val managerUid: Int
) : IPorterSession.Stub() {
    private val preview = VirtualAppDisplay(shell)
    private val phone = PorterPhone(shell)
    private val trees = PorterTrees()
    private val system = PorterSystem(shell)

    private fun enforceManager() {
        check(Binder.getCallingUid() == managerUid) { "Unrecognized manager" }
    }

    override fun getServerUid(): Int {
        enforceManager()
        return Process.myUid()
    }

    private inline fun <T> managed(block: PorterSystem.() -> T): T {
        enforceManager()
        return try {
            asShell { system.block() }
        } catch (_: java.io.IOException) {
            throw IllegalStateException("System service unavailable")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("System operation interrupted")
        }
    }

    override fun readDiagnostics(topic: String) = managed { diagnostics(topic).toString() }
    override fun listRunningApps(limit: Int) = managed { runningApps(limit).toString() }
    override fun readDisplaySetting(key: String) = managed { setting(key) }
    override fun updateDisplaySetting(key: String, expected: Int, value: Int) =
        managed { changeSetting(key, expected, value) }
    override fun stoppableAppUid(packageName: String) = managed { eligibleUid(packageName) }
    override fun stopUserApp(packageName: String, expectedUid: Int) =
        managed { forceStop(packageName, expectedUid) }

    override fun runReviewedShell(command: String, check: IFileCheck): String = managed {
        PorterShell().run(command) { check.active() }.toString()
    }

    private fun files(check: IFileCheck?, operation: (SharedDisk) -> JSONObject): String {
        enforceManager()
        return asShell {
            var nextCheck = 0L
            val disk = shell.diskForUser {
                val now = android.os.SystemClock.elapsedRealtime()
                if (check != null && now >= nextCheck) {
                    if (!check.active()) throw IllegalStateException("File task stopped")
                    nextCheck = now + 125L
                }
            }
            try {
                operation(disk).toString()
            } catch (_: TooManyFiles) {
                JSONObject().put("tooLarge", true).toString()
            } catch (_: java.io.IOException) {
                throw IllegalStateException("Shared file unavailable")
            }
        }
    }

    override fun findSharedFiles(directory: String, query: String, order: String, limit: Int, check: IFileCheck) =
        files(check) { it.search(directory, query, order, limit) }

    override fun readSharedText(path: String) = files(null) { it.read(path) }

    override fun previewSharedEdit(kind: String, item: String, destination: String, text: String, check: IFileCheck) =
        files(check) { it.preview(kind, item, destination, text) }

    override fun applySharedEdit(kind: String, item: String, destination: String, text: String, fingerprint: String,
        check: IFileCheck) = files(check) { it.apply(kind, item, destination, text, fingerprint) }

    override fun stop() {
        enforceManager()
        asShell {
            trees.close()
            preview.release()
        }
        exitProcess(0)
    }

    override fun openPreview(activity: ComponentName, output: Surface, allowExistingTask: Boolean) =
        openDisplay(activity, output, allowExistingTask, task = false)

    override fun openTaskDisplay(activity: ComponentName, output: Surface, allowExistingTask: Boolean) =
        openDisplay(activity, output, allowExistingTask, task = true)

    private fun openDisplay(activity: ComponentName, output: Surface, allowExistingTask: Boolean, task: Boolean): Int {
        try {
            enforceManager()
            return asShell { preview.open(activity, output, allowExistingTask, task) }
        } finally {
            // This process owns the parcelled Surface reference, not the client's texture.
            output.release()
        }
    }

    override fun isPreviewTarget(displayId: Int): Boolean {
        enforceManager()
        return asShell { preview.isTarget(displayId) }
    }

    override fun awaitTaskPower(displayId: Int, restore: Boolean): Boolean {
        enforceManager()
        return asShell { preview.awaitTaskPower(displayId, restore) }
    }

    override fun closePreview(displayId: Int) {
        enforceManager()
        asShell { preview.close(displayId) }
    }

    override fun previewTouch(displayId: Int, action: Int, x: Float, y: Float): Boolean {
        enforceManager()
        return asShell {
            preview.input(displayId, checkTarget = action == MotionEvent.ACTION_DOWN) { touch(action, x, y) }
        }
    }

    override fun previewKey(displayId: Int, keyCode: Int): Boolean {
        enforceManager()
        return asShell { preview.input(displayId) { key(keyCode) } }
    }

    override fun previewText(displayId: Int, text: String): Boolean {
        enforceManager()
        return asShell { preview.input(displayId) { type(text) } }
    }

    override fun phoneArea(pkg: String): Rect? {
        enforceManager()
        return asShell { phone.area(pkg) }
    }

    override fun phoneRegion(pkg: String, window: Rect): Rect? {
        enforceManager()
        return asShell { phone.area(pkg, window) }
    }

    override fun capturePhone(pkg: String, area: Rect): android.graphics.Bitmap? {
        enforceManager()
        return asShell { phone.capture(pkg, area) }
    }

    override fun phoneGesture(pkg: String, area: Rect, kind: String, x: Int, y: Int,
                              endX: Int, endY: Int, check: IFileCheck): Boolean {
        enforceManager()
        return asShell { phone.gesture(pkg, area, kind, x, y, endX, endY, check) }
    }

    override fun screenTree(displayId: Int, pkg: String, area: Rect?, owner: IFileCheck): Bundle? {
        enforceManager()
        return asShell {
            trees.read(displayId, pkg, area, owner) {
                when {
                    displayId == 0 -> area != null && phone.area(pkg) == area
                    displayId > 0 -> area == null && preview.isTarget(displayId, pkg)
                    else -> false
                }
            }
        }
    }

    override fun releaseScreenTree(owner: IFileCheck) {
        enforceManager()
        asShell { trees.release(owner.asBinder()) }
    }

    override fun replaceSurface(displayId: Int, output: Surface): Boolean {
        try {
            enforceManager()
            return asShell { preview.replaceSurface(displayId, output) }
        } finally {
            output.release()
        }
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
