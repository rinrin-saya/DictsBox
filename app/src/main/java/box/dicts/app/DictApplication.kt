package box.dicts.app

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import box.dicts.app.data.ForegroundTasks
import box.dicts.app.data.AppTemporaryFiles
import box.dicts.app.data.ProcessingArtifactCache

/** Retain live tasks/results across Activity finish; process death never replays writes/uploads. */
class DictApplication : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    internal val backgroundTasks by lazy { ForegroundTasks(this) }
    private var activities = 0

    override fun onCreate() {
        super.onCreate()
        box.dicts.app.data.TaskNotificationChannels.initialize(this)
        // No workers exist yet; remove only stale, unowned engine outputs.
        val legacyTemporaryFiles = AppTemporaryFiles.pruneProcessingOutputs(cacheDir)
        val temporaryFiles = AppTemporaryFiles.pruneProcessingOutputs(ProcessingArtifactCache(this).directory)
        if (!legacyTemporaryFiles || !temporaryFiles) {
            android.util.Log.w("DictsBox", "部分词库临时缓存未能清理，将在下次启动重试")
        }
    }

    internal fun attachActivity() { activities++ }
    internal fun detachActivity(changingConfigurations: Boolean) {
        activities--
        if (activities == 0 && !changingConfigurations && !backgroundTasks.running.value) {
            viewModelStore.clear()
        }
        // If the last Activity left during work, retain completed results until the user returns.
    }
}
