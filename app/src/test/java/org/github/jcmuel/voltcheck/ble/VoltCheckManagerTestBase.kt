package org.github.jcmuel.voltcheck.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import org.github.jcmuel.voltcheck.testutil.FakeDevice
import org.github.jcmuel.voltcheck.testutil.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import java.util.PriorityQueue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Shared fixture for the [VoltCheckManager] integration tests.
 *
 * Each concrete test class in this package extends this base to reuse the
 * virtual-clock [Scheduler], the faked [FakeDevice], and the paced GATT
 * bring-up helper. Time is driven by an injected virtual [Clock] so the state
 * machine is deterministic; GATT event sequencing is replayed by [FakeDevice].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("UnnecessaryAbstractClass") // shared test fixture base with no abstract members
abstract class VoltCheckManagerTestBase {
    protected lateinit var app: Application
    protected lateinit var appShadow: ShadowApplication
    protected lateinit var adapter: BluetoothAdapter
    protected lateinit var device: FakeDevice

    protected var nowMillis: Long = 1_000_000L
    protected val clock =
        object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
        }

    protected lateinit var scheduler: TestScheduler
    protected lateinit var manager: VoltCheckManager

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        appShadow = shadowOf(app)
        adapter =
            (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        device = FakeDevice(app)
        @Suppress("UsePropertyAccessSyntax") // ShadowBluetoothAdapter.isEnabled() is protected
        shadowOf(adapter).setEnabled(true)
        appShadow.grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        device.exposeCccd = true
        device.primeForConnection()
        scheduler = TestScheduler { nowMillis }
        manager = VoltCheckManager(app, scheduler = scheduler, clock = clock)
        assertEquals(BleState.Idle, manager.state.value)
    }

    /** Advances the virtual clock and fires every runnable due by then. */
    protected fun advance(millis: Long) {
        nowMillis += millis
        scheduler.runDue(nowMillis)
    }

    /**
     * Connects the manager to the faked device and completes the paced GATT bring-up.
     *
     * The shadow's `discoverServices` auto-fires `onServicesDiscovered(GATT_SUCCESS)`,
     * so a successful discovery needs no explicit replay — only the pacing advances.
     */
    protected fun connectAndSubscribe() {
        manager.start()
        device.advertise()
        device.connect()
        advance(GATT_STEP_DELAY) // discoverStep fires; discovery auto-completes
        advance(GATT_STEP_DELAY) // subscribeStep fires (CCCD write)
        advance(GATT_STEP_DELAY) // armStep fires (version command)
        // Version frame so the manager leaves Subscribing toward Receiving.
        device.notify(VERSION_FRAME)
    }

    protected class TestScheduler(
        private val now: () -> Long,
    ) : Scheduler {
        private data class Scheduled(
            val due: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private val queue = PriorityQueue<Scheduled>(compareBy({ it.due }, { it.seq }))
        private val counter =
            java.util.concurrent.atomic
                .AtomicLong(0)

        override fun postDelayed(
            runnable: Runnable,
            delayMillis: Long,
        ) {
            queue.add(Scheduled(now() + delayMillis, counter.getAndIncrement(), runnable))
        }

        override fun removeCallbacks(runnable: Runnable) {
            queue.removeIf { it.runnable === runnable }
        }

        /**
         * Fires every runnable scheduled at or before [nowMillis], in deadline order.
         *
         * Runnables may schedule further due work, so the queue head is re-checked on each
         * iteration until it is empty or its earliest runnable is not yet due.
         */
        fun runDue(nowMillis: Long) {
            while (fireNextDueAtOrBefore(nowMillis)) {
                // loop continues: a fired runnable may have scheduled more due work
            }
        }

        /**
         * Fires the earliest runnable due at or before [nowMillis].
         *
         * @return true if a runnable was fired (more may be due), false if the queue is empty
         *   or its head is not yet due.
         */
        @Suppress("UnreachableCode") // elvis-return guard; detekt type-resolution false positive
        private fun fireNextDueAtOrBefore(nowMillis: Long): Boolean {
            val next = queue.peek() ?: return false
            if (next.due > nowMillis) {
                return false
            }
            queue.poll()
            next.runnable.run()
            return true
        }
    }

    companion object {
        const val SCAN_TIMEOUT = 15_000L
        const val SCAN_TICK = 1_000L
        const val RECONNECT_DELAY = 2_000L
        const val POLL_DELAY = 5_000L
        const val SUBSCRIPTION_TIMEOUT = 10_000L
        const val GATT_STEP_DELAY = 150L
        const val GATT_ERROR = 0xC9

        // Binary frames as the device puts them on the wire (padded to a whole cipher block):

        // D155 01 | major=01 | minor=08 (1.8) | flag=00 | trailer=80 01
        val VERSION_FRAME = hexToBytes("D155010108008001")

        // D155 07 | flag=00 | temp=19 (25C) | status=02 | power=01 | volt=04EC (12.60)
        // followed by trailer bytes the parser ignores; the non-ASCII trailer
        // keeps the decode test meaningful.
        val REAL_DATA_FRAME =
            hexToBytes("D155070019020104EC" + "C080C080C080C080")

        // D155 07 | flag=FF (ack)
        val ACK_FRAME = hexToBytes("D15507FF")
    }
}
