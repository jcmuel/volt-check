package org.github.jcmuel.voltcheck.ble

import android.os.Handler
import android.os.Looper

/**
 * Minimal scheduling surface the manager needs. The production implementation
 * ([HandlerScheduler]) is backed by a main-looper [Handler]; tests inject a
 * virtual-clock implementation so the state machine is deterministic.
 */
interface Scheduler {
    fun postDelayed(
        runnable: Runnable,
        delayMillis: Long,
    )

    fun removeCallbacks(runnable: Runnable)
}

/** [Scheduler] backed by the main-looper [Handler]. */
internal class HandlerScheduler : Scheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun postDelayed(
        runnable: Runnable,
        delayMillis: Long,
    ) {
        handler.postDelayed(runnable, delayMillis)
    }

    override fun removeCallbacks(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }
}
