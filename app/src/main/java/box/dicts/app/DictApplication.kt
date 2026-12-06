package box.dicts.app

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import box.dicts.app.data.ForegroundTasks

/** Retain live tasks/results across Activity finish; process death never replays writes/uploads. */
class DictApplication : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    internal val backgroundTasks by lazy { ForegroundTasks(this) }
    private var activities = 0

    internal fun attachActivity() { activities++ }
    internal fun detachActivity(changingConfigurations: Boolean) {
        activities--
        if (activities == 0 && !changingConfigurations && !backgroundTasks.running.value) {
            viewModelStore.clear()
        }
        // If the last Activity left during work, retain completed results until the user returns.
    }
}
