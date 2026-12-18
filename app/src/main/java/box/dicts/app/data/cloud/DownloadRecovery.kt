package box.dicts.app.data.cloud

import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** Retry transport only, never CloudException (which also extends IOException), disk IO or writes to SAF. */
internal object DownloadRetry {
    // Two retries after the initial full-response attempt.
    const val SINGLE_RETRIES = 2
    const val RETRY_DELAY_MILLIS = 3_000L
    class NetworkFailure(message: String) : IOException(message)
    class Exhausted(val reason: String, val retries: Int) : IOException("下载网络重试耗尽")

    fun transientStatus(status: Int) = status == 408 || status == 429 || status in 500..599

    fun <T> network(block: () -> T): T = try { block() }
    catch (error: CloudException) { throw error }
    catch (error: NetworkFailure) { throw error }
    catch (error: Exhausted) { throw error }
    catch (error: IOException) {
        throw NetworkFailure(when (error) {
            is SocketTimeoutException -> "下载连接或读取超时"
            is UnknownHostException -> "下载域名解析失败"
            is SSLException -> "下载安全连接失败"
            else -> "下载连接中断"
        })
    }

    /** Preserve the primary protocol/cancellation/disk failure if closing the socket also fails. */
    fun <T> useInput(input: InputStream, remote: Boolean = true, block: () -> T): T {
        var completed = false
        try { return block().also { completed = true } }
        finally {
            if (completed) {
                if (remote) network { input.close() } else input.close()
            } else {
                // Do not attach raw socket exceptions/signed URLs to a safe primary exception.
                runCatching { input.close() }
            }
        }
    }

    private fun active(check: () -> Unit) {
        check()
        if (Thread.currentThread().isInterrupted) throw CancellationException()
    }

    /** Bounded blocking wait on the IO worker; cancellation is checked at least every 100 ms. */
    fun pause(milliseconds: Long, check: () -> Unit) {
        var remaining = milliseconds
        while (remaining > 0L) {
            active(check)
            val slice = minOf(100L, remaining)
            try { Thread.sleep(slice) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw CancellationException() }
            remaining -= slice
        }
        active(check)
    }

    /** Observe the existing cancellable wait. Null clears the display when waiting ends, including on cancellation. */
    fun waitForRetry(
        check: () -> Unit, wait: (Long, () -> Unit) -> Unit,
        nanoTime: () -> Long = System::nanoTime, onCountdown: ((Int?) -> Unit)? = null,
    ) {
        active(check)
        if (onCountdown == null) {
            wait(RETRY_DELAY_MILLIS, check)
        } else {
            var displayed = 0
            fun update(remainingMillis: Long) {
                val seconds = ((remainingMillis.coerceAtLeast(1L) + 999L) / 1_000L).toInt()
                if (seconds != displayed) {
                    displayed = seconds
                    onCountdown(seconds)
                }
            }
            try {
                update(RETRY_DELAY_MILLIS)
                val start = nanoTime()
                wait(RETRY_DELAY_MILLIS) {
                    active(check)
                    update(RETRY_DELAY_MILLIS - (nanoTime() - start) / 1_000_000L)
                }
            } finally {
                onCountdown(null)
            }
        }
        active(check) // Waiting or cancellation must never dispatch an extra request.
    }

    fun <T> run(check: () -> Unit, onRetry: (Int) -> Unit = {}, maxRetries: Int = SINGLE_RETRIES,
        wait: (Long, () -> Unit) -> Unit = ::pause, onRetryCountdown: ((Int, Int?) -> Unit)? = null,
        block: () -> T): T {
        require(maxRetries >= 0)
        for (attempt in 0..maxRetries) {
            active(check)
            try { return block() }
            catch (error: NetworkFailure) {
                active(check) // A disconnect caused by cancellation must not open another connection.
                if (attempt == maxRetries) throw Exhausted(error.message ?: "下载连接中断", maxRetries)
                val retry = attempt + 1
                onRetry(retry)
                waitForRetry(check, wait, onCountdown = onRetryCountdown?.let { publish ->
                    { seconds: Int? -> publish(retry, seconds) }
                })
            }
        }
        error("unreachable")
    }
}
