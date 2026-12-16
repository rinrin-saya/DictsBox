package box.dicts.app.data

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

internal object IslandShizuku {
    fun ready(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission(): String = try {
        if (!Shizuku.pingBinder()) "请先启动 Shizuku，再返回授权"
        else if (ready()) "Shizuku 已授权"
        else { Shizuku.requestPermission(1704); "请在 Shizuku 弹窗中授权" }
    } catch (_: Exception) { "无法请求 Shizuku 授权，请检查 Shizuku 是否运行" }

    class Connection(val gate: IIslandGate, private val args: Shizuku.UserServiceArgs,
        private val connection: ServiceConnection) {
        fun release() {
            // Leave the remote watchdog alive when restoration failed.
            if (runCatching { gate.restore() }.getOrDefault(false)) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
    }

    suspend fun connect(context: Context): Connection {
        check(ready()) { "请先启动并授权 Shizuku" }
        val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, IslandGateService::class.java.name))
            .daemon(true).processNameSuffix("island_gate").version(1)
        return withTimeout(5000L) {
            suspendCancellableCoroutine { continuation ->
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        if (!continuation.isActive) return
                        if (binder == null) continuation.cancel(IllegalStateException("Shizuku 返回空服务"))
                        else continuation.resume(Connection(IIslandGate.Stub.asInterface(binder), args, this))
                    }
                    override fun onServiceDisconnected(name: ComponentName?) = Unit
                }
                continuation.invokeOnCancellation {
                    runCatching { Shizuku.unbindUserService(args, connection, true) }
                }
                try { Shizuku.bindUserService(args, connection) }
                catch (error: Exception) { continuation.cancel(error) }
            }
        }
    }
}
