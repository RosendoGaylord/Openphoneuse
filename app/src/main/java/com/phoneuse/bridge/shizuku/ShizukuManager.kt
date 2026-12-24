package com.phoneuse.bridge.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import com.phoneuse.BuildConfig
import com.phoneuse.bridge.BridgeConstants
import com.phoneuse.bridge.BridgeEventLog
import com.phoneuse.bridge.ShizukuState
import com.phoneuse.bridge.ShizukuStatusSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

data class ShizukuExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val errorCode: String? = null,
) {
    val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode == null
}

/**
 * Optional Shizuku lifecycle & IPC manager.
 * Completely safe when Shizuku is absent, stopped, or revoked — never throws out of status checks
 * and never interferes with existing Luimas Accessibility features.
 */
class ShizukuManager(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatusSnapshot(ShizukuState.NOT_INSTALLED))
    val status: StateFlow<ShizukuStatusSnapshot> = _status.asStateFlow()

    private val bindMutex = Mutex()
    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var shellService: IShizukuShellService? = null

    @Volatile
    private var pendingBind: CompletableDeferred<IShizukuShellService?>? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, ShizukuShellService::class.java.name),
    )
        .daemon(false)
        .processNameSuffix("luimas_shizuku")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        BridgeEventLog.info("ShizukuManager", "Shizuku binder received")
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        BridgeEventLog.warn("ShizukuManager", "Shizuku binder died; falling back to Accessibility")
        shellService = null
        pendingBind?.complete(null)
        pendingBind = null
        _status.value = _status.value.copy(
            state = ShizukuState.DISCONNECTED,
            binderAlive = false,
            userServiceBound = false,
            detail = "Shizuku service disconnected",
        )
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            BridgeEventLog.info("ShizukuManager", "Shizuku permission result: granted=$granted")
            refreshStatus()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = IShizukuShellService.Stub.asInterface(service)
            shellService = stub
            pendingBind?.complete(stub)
            BridgeEventLog.info("ShizukuManager", "Shizuku UserService connected")
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            pendingBind?.complete(null)
            BridgeEventLog.warn("ShizukuManager", "Shizuku UserService disconnected")
            refreshStatus()
        }
    }

    fun registerListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (t: Throwable) {
            listenersRegistered.set(false)
            BridgeEventLog.warn("ShizukuManager", "Could not register Shizuku listeners: ${t.message}")
        }
    }

    fun unregisterListeners() {
        if (!listenersRegistered.compareAndSet(true, false)) return
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionListener) }
        unbindUserService()
    }

    fun isPackageInstalled(): Boolean = try {
        context.packageManager.getPackageInfo(BridgeConstants.SHIZUKU_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    fun refreshStatus(): ShizukuStatusSnapshot {
        registerListeners()
        val installed = isPackageInstalled()
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!binderAlive) {
            val state = if (installed) ShizukuState.STOPPED else ShizukuState.NOT_INSTALLED
            val snap = ShizukuStatusSnapshot(
                state = state,
                installed = installed,
                binderAlive = false,
                detail = if (installed) "Start Shizuku via Wireless Debugging or ADB" else "Shizuku app is not installed (optional)",
            )
            _status.value = snap
            return snap
        }

        val version = runCatching { Shizuku.getVersion() }.getOrNull()
        val uid = runCatching { Shizuku.getUid() }.getOrNull()
        val permission = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        val snap = ShizukuStatusSnapshot(
            state = if (permission) ShizukuState.READY else ShizukuState.PERMISSION_REQUIRED,
            installed = installed,
            binderAlive = true,
            permissionGranted = permission,
            serverUid = uid,
            serverVersion = version,
            userServiceBound = shellService?.asBinder()?.isBinderAlive == true,
            detail = if (permission) {
                "Connected (UID=${uid ?: "?"}, API=${version ?: "?"})"
            } else {
                "Tap 'Request Shizuku Permission' to authorize optional backend"
            },
        )
        _status.value = snap
        return snap
    }

    fun requestPermission(): Boolean {
        val snap = refreshStatus()
        if (!snap.binderAlive) return false
        if (snap.permissionGranted) return true
        return try {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                BridgeEventLog.info("ShizukuManager", "User previously denied Shizuku permission; prompting again")
            }
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            true
        } catch (t: Throwable) {
            BridgeEventLog.warn("ShizukuManager", "requestPermission failed: ${t.message}")
            false
        }
    }

    suspend fun ensureUserService(timeoutMs: Long = 5_000L): IShizukuShellService? = bindMutex.withLock {
        val existing = shellService
        if (existing != null && runCatching { existing.asBinder().isBinderAlive }.getOrDefault(false)) {
            return existing
        }
        shellService = null
        val snap = refreshStatus()
        if (!snap.isUsable) return null

        val deferred = CompletableDeferred<IShizukuShellService?>()
        pendingBind = deferred
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            pendingBind = null
            BridgeEventLog.warn("ShizukuManager", "bindUserService failed: ${t.message}")
            return null
        }
        val bound = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (bound == null) {
            pendingBind = null
            BridgeEventLog.warn("ShizukuManager", "Timed out binding Shizuku UserService")
        }
        return bound
    }

    fun unbindUserService() {
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        shellService = null
        pendingBind?.complete(null)
        pendingBind = null
    }

    suspend fun execAllowlisted(
        argv: List<String>,
        timeoutMs: Long = 8_000L,
        binaryBase64: Boolean = false,
    ): ShizukuExecResult = withContext(Dispatchers.IO) {
        val validation = ShizukuCommandValidator.validate(argv)
        if (validation is ShizukuCommandValidator.Result.Denied) {
            return@withContext ShizukuExecResult(-1, "", validation.reason, errorCode = "SHIZUKU_COMMAND_DENIED")
        }
        val snap = refreshStatus()
        if (!snap.binderAlive) {
            return@withContext ShizukuExecResult(-1, "", snap.detail, errorCode = "SHIZUKU_UNAVAILABLE")
        }
        if (!snap.permissionGranted) {
            return@withContext ShizukuExecResult(-1, "", "Shizuku permission not granted", errorCode = "SHIZUKU_NO_PERMISSION")
        }
        val svc = ensureUserService()
            ?: return@withContext ShizukuExecResult(-1, "", "Failed to bind Shizuku UserService", errorCode = "SHIZUKU_DISCONNECTED")

        try {
            val raw = svc.execAllowlisted(argv.toTypedArray(), timeoutMs, binaryBase64)
            val json = JSONObject(raw)
            val timedOut = json.optBoolean("timedOut", false)
            ShizukuExecResult(
                exitCode = json.optInt("exitCode", -1),
                stdout = json.optString("stdout", ""),
                stderr = json.optString("stderr", ""),
                timedOut = timedOut,
                errorCode = if (timedOut) "SHIZUKU_TIMEOUT" else null,
            )
        } catch (_: RemoteException) {
            shellService = null
            _status.value = _status.value.copy(
                state = ShizukuState.DISCONNECTED,
                userServiceBound = false,
                detail = "Shizuku UserService remote exception",
            )
            ShizukuExecResult(-1, "", "Shizuku remote call failed", errorCode = "SHIZUKU_DEAD_BINDER")
        } catch (t: Throwable) {
            ShizukuExecResult(-1, "", t.message ?: t.javaClass.simpleName, errorCode = "SHIZUKU_EXEC_ERROR")
        }
    }

    fun cancelActive() {
        val svc = shellService ?: return
        runCatching { svc.cancelActive() }
    }

    companion object {
        const val REQUEST_CODE_SHIZUKU = 4207
    }
}
