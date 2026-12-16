package box.dicts.app.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** A partially failed arm still requires restoration; cancellation cannot skip cleanup. */
internal suspend fun withIslandValidation(
    arm: () -> Unit,
    publish: () -> Unit,
    awaitValidation: suspend () -> Unit,
    restore: () -> Boolean,
) {
    try {
        arm()
        publish()
        awaitValidation()
    } finally {
        withContext(NonCancellable) {
            check(restore()) { "小米推送联网状态未确认恢复，请点击恢复；必要时重启手机" }
        }
    }
}
