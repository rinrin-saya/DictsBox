package kirakira.dokidoki.data.cloud

/** One atomic-file writer. Flush also drains edits received during an earlier write. */
internal class LatestConfigurationWriter<T>(initial: T, private val write: (T) -> Unit) {
    private val values = Any()
    private val writes = Any()
    private var wanted = initial
    private var revision = 0L
    private var persisted = 0L

    fun current(): T = synchronized(values) { wanted }
    fun hasPending(): Boolean = synchronized(values) { revision != persisted }

    fun replaceLoaded(value: T) = synchronized(writes) {
        synchronized(values) {
            check(revision == persisted) { "Cannot replace unsaved configuration" }
            wanted = value
        }
    }

    fun update(change: (T) -> T): T = synchronized(values) {
        val next = change(wanted)
        if (next != wanted) { wanted = next; revision++ }
        wanted
    }

    fun flush() = synchronized(writes) {
        while (true) {
            val snapshot = synchronized(values) {
                if (revision == persisted) null else revision to wanted
            } ?: break
            write(snapshot.second)
            synchronized(values) { persisted = snapshot.first }
        }
    }
}
