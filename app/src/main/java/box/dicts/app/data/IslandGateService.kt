package box.dicts.app.data

import android.os.IBinder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Shizuku shell process. Restores even if the app dies during the validation window. */
class IslandGateService : IIslandGate.Stub() {
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var pending: ScheduledFuture<*>? = null
    private var restoreAction: (() -> Unit)? = null

    private fun call(target: Any, name: String, vararg args: Any): Any? {
        val method = target.javaClass.methods.first { it.name == name && it.parameterCount == args.size }
        return method.invoke(target, *args)
    }

    @Synchronized override fun arm(uid: Int): Boolean {
        if (uid < 10000 || !restore()) return false
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "connectivity") as IBinder
            val stub = Class.forName("android.net.IConnectivityManager\$Stub")
            val service = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
            // Refuse backends without getters: never guess the previous firewall policy.
            val chain = 9
            val oldRule = call(service, "getUidFirewallRule", chain, uid) as Int
            val oldEnabled = call(service, "getFirewallChainEnabled", chain) as Boolean
            restoreAction = {
                call(service, "setUidFirewallRule", chain, uid, oldRule)
                if (!oldEnabled) call(service, "setFirewallChainEnabled", chain, false)
            }
            pending = watchdog.schedule({ restore() }, 1500, TimeUnit.MILLISECONDS)
            if (!oldEnabled) call(service, "setFirewallChainEnabled", chain, true)
            call(service, "setUidFirewallRule", chain, uid, 2)
            true
        } catch (_: Exception) {
            restore()
            false
        }
    }

    @Synchronized override fun restore(): Boolean {
        val action = restoreAction ?: return true
        return try {
            action()
            restoreAction = null
            pending?.cancel(false)
            pending = null
            true
        } catch (_: Exception) {
            // Retain state and keep retrying in the privileged process.
            pending = watchdog.schedule({ restore() }, 1500, TimeUnit.MILLISECONDS)
            false
        }
    }

    override fun destroy() {
        if (restore()) {
            watchdog.shutdown()
            kotlin.system.exitProcess(0)
        }
    }
}
