package jp.co.soramitsu.common.data.storage.pin

import jp.co.soramitsu.common.data.storage.Preferences

/**
 * Wrong-PIN delays shared by every place that checks the wallet PIN, so that
 * no entry point offers more guesses than another: five attempts without a
 * delay, then a wait that starts at 30 seconds and doubles with each further
 * wrong PIN up to five minutes. Callers compare no PIN while a delay runs.
 *
 * A PIN counts as wrong before it is compared, in a write that has reached the
 * file: see [start]. Killing the app during the check or right after it, or
 * leaving the screen, therefore gives no free guess. Only the right PIN, a
 * biometric unlock or a newly saved PIN clear the count. The limiter never
 * reads, changes or deletes the PIN or any wallet key.
 */
class PinAttemptLimiter(
    private val preferences: Preferences,
    private val clock: PinAttemptClock = PinAttemptClock.system
) {

    /** Milliseconds until the PIN may be checked again; zero when it may be checked now. */
    fun remainingDelayMillis(): Long {
        synchronized(lock) {
            val scheduled = delayAfterFailures(storedFailures())
            if (preferences.contains(PREFS_LEGACY_LOCK_UNTIL_MS)) adoptLegacyLock(scheduled)
            if (scheduled == 0L) return 0L
            val start = storedStart() ?: return 0L
            val sinceBoot = clock.sinceBoot()
            val wallClock = clock.wallClock()
            val remaining = remainingMillis(scheduled, start, sinceBoot, wallClock)
            if (remaining == 0L) {
                // This delay is over. Forgetting when it started keeps a later restart from bringing it back.
                forgetStart()
            } else if (sinceBoot < start.sinceBoot) {
                // First look since a restart: move the start onto this boot's clock, so the delay keeps
                // counting down and cannot come back once this boot's time passes the old value.
                val elapsed = scheduled - remaining
                saveStart(DelayStart(saturatedMinus(sinceBoot, elapsed), saturatedMinus(wallClock, elapsed)))
            }
            return remaining
        }
    }

    /**
     * Must come before every comparison of a typed PIN. Counts that PIN as wrong already, or says that a delay is
     * running and nothing may be compared. The caller then calls [reset] for the right PIN, [withdraw] if nothing could
     * be compared, and nothing for a wrong PIN.
     *
     * @throws PinAttemptNotStoredException if the count cannot be written; nothing may be compared then
     */
    fun start(): PinAttempt {
        synchronized(lock) {
            val remaining = remainingDelayMillis()
            if (remaining > 0L) return PinAttempt.Delayed(remaining)
            registerFailure()
            return PinAttempt.Counted(resets)
        }
    }

    /**
     * Counts one PIN as wrong and returns the delay before the next check. The count and the start of the delay reach
     * the file in one write before this returns.
     *
     * @throws PinAttemptNotStoredException if they cannot, for example because the phone's storage is full. The caller
     * must compare nothing: an unwritten count is lost when the app is killed. The count is then as it was, so trying
     * again on a full phone never adds up to a delay.
     */
    fun registerFailure(): Long {
        synchronized(lock) {
            val previous = storedFailures()
            val failures = if (previous < Int.MAX_VALUE) previous + 1 else previous
            val delay = delayAfterFailures(failures)
            val start = if (delay > 0L) DelayStart(clock.sinceBoot(), clock.wallClock()) else null
            val previousStart = storedStart()
            if (!store(failures, start)) {
                // A refused write still changed memory. Nothing will be compared, so this attempt must not stay there.
                store(previous, previousStart)
                throw PinAttemptNotStoredException()
            }
            return delay
        }
    }

    /**
     * Takes back an [attempt] in which no PIN could be compared, such as when this device cannot read the stored one.
     * It never takes back another attempt: after a [reset] the count no longer includes this one. If this write is lost,
     * the count is one too high, never too low.
     */
    fun withdraw(attempt: PinAttempt.Counted) {
        synchronized(lock) {
            val failures = storedFailures()
            if (attempt.resets == resets && failures > 0) store(failures - 1, start = null)
        }
    }

    /** One write for the count and the start of its delay; true once it is on disk. */
    private fun store(failures: Int, start: DelayStart?): Boolean {
        val values = mutableMapOf<String, Any>()
        if (failures > 0) values[PREFS_PIN_FAILED_ATTEMPTS] = failures
        if (start != null) {
            values[PREFS_DELAY_START_SINCE_BOOT_MS] = start.sinceBoot
            values[PREFS_DELAY_START_WALL_CLOCK_MS] = start.wallClock
        }
        return preferences.replaceValuesDurably(values, LIMITER_KEYS - values.keys)
    }

    /** Clears the count after the right PIN, a biometric unlock or a newly saved PIN. */
    fun reset() {
        synchronized(lock) {
            resets++
            preferences.removeField(PREFS_PIN_FAILED_ATTEMPTS)
            forgetStart()
            preferences.removeField(PREFS_LEGACY_LOCK_UNTIL_MS)
        }
    }

    /**
     * Releases before this one kept the end of a delay on the wall clock, where a clock set back
     * stretches it. Only what is left of that delay carries over, and never more than this schedule
     * allows for the stored count. The count itself stays.
     */
    private fun adoptLegacyLock(scheduled: Long) {
        val lockUntil = storedLong(PREFS_LEGACY_LOCK_UNTIL_MS)
        val wallClock = clock.wallClock()
        val remaining = if (lockUntil == null) 0L else saturatedMinus(lockUntil, wallClock).coerceIn(0L, scheduled)
        if (remaining > 0L) {
            val elapsed = scheduled - remaining
            saveStart(DelayStart(saturatedMinus(clock.sinceBoot(), elapsed), saturatedMinus(wallClock, elapsed)))
        } else {
            forgetStart()
        }
        preferences.removeField(PREFS_LEGACY_LOCK_UNTIL_MS)
    }

    private fun storedFailures(): Int = try {
        preferences.getInt(PREFS_PIN_FAILED_ATTEMPTS, 0).coerceAtLeast(0)
    } catch (_: ClassCastException) {
        // A value of another type is no count: no delay, and the next wrong PIN replaces it.
        0
    }

    private fun storedStart(): DelayStart? {
        val sinceBoot = storedLong(PREFS_DELAY_START_SINCE_BOOT_MS) ?: return null
        val wallClock = storedLong(PREFS_DELAY_START_WALL_CLOCK_MS) ?: return null
        return DelayStart(sinceBoot, wallClock)
    }

    private fun storedLong(key: String): Long? = try {
        if (preferences.contains(key)) preferences.getLong(key, 0L) else null
    } catch (_: ClassCastException) {
        null
    }

    private fun saveStart(start: DelayStart) {
        preferences.putLong(PREFS_DELAY_START_SINCE_BOOT_MS, start.sinceBoot)
        preferences.putLong(PREFS_DELAY_START_WALL_CLOCK_MS, start.wallClock)
    }

    private fun forgetStart() {
        preferences.removeField(PREFS_DELAY_START_SINCE_BOOT_MS)
        preferences.removeField(PREFS_DELAY_START_WALL_CLOCK_MS)
    }

    /** When the current delay started, on each clock. */
    internal data class DelayStart(val sinceBoot: Long, val wallClock: Long)

    companion object {
        const val ATTEMPTS_WITHOUT_DELAY = 5
        const val FIRST_DELAY_MILLIS = 30_000L
        const val MAXIMUM_DELAY_MILLIS = 5 * 60_000L

        private const val PREFS_PIN_FAILED_ATTEMPTS = "prefs_pin_failed_attempts"
        private const val PREFS_DELAY_START_SINCE_BOOT_MS = "prefs_pin_delay_start_since_boot_ms"
        private const val PREFS_DELAY_START_WALL_CLOCK_MS = "prefs_pin_delay_start_wall_clock_ms"

        /** The end of a delay on the wall clock, as releases before this one stored it. */
        private const val PREFS_LEGACY_LOCK_UNTIL_MS = "prefs_pin_lock_until_ms"
        private val LIMITER_KEYS = setOf(
            PREFS_PIN_FAILED_ATTEMPTS, PREFS_DELAY_START_SINCE_BOOT_MS, PREFS_DELAY_START_WALL_CLOCK_MS, PREFS_LEGACY_LOCK_UNTIL_MS
        )
        private const val MAX_DOUBLINGS = 16
        private const val MILLIS_IN_SECOND = 1_000L

        /** Limiters made in different places share one count, so their updates take one lock. */
        private val lock = Any()

        /** How often the count was cleared in this process; an attempt older than that is no longer counted. */
        private var resets = 0L

        fun delayAfterFailures(failures: Int): Long {
            if (failures < ATTEMPTS_WITHOUT_DELAY) return 0L
            val doublings = minOf(failures - ATTEMPTS_WITHOUT_DELAY, MAX_DOUBLINGS)
            return minOf(FIRST_DELAY_MILLIS shl doublings, MAXIMUM_DELAY_MILLIS)
        }

        /** Whole seconds to show for a running delay, rounded up so that it never reads zero. */
        fun secondsLeft(remainingMillis: Long): Int {
            val bounded = remainingMillis.coerceIn(1L, MAXIMUM_DELAY_MILLIS)
            return ((bounded + MILLIS_IN_SECOND - 1) / MILLIS_IN_SECOND).toInt()
        }

        /**
         * Time since boot is the reference: the user cannot move it, so a changed wall clock neither
         * shortens nor extends a delay while the device stays on. After a restart that clock starts
         * again from zero. The time since boot has then certainly passed, and a wall clock that agrees
         * may show more. The result never exceeds the scheduled delay and keeps counting down in real
         * time, so no clock change can cause a long or permanent lockout. A restart noticed only after
         * this boot's time passed the recorded value counts as the same boot, which can only lengthen
         * the wait, never beyond the scheduled delay.
         */
        internal fun remainingMillis(scheduled: Long, start: DelayStart, sinceBoot: Long, wallClock: Long): Long {
            if (scheduled <= 0L) return 0L
            val elapsed = if (sinceBoot >= start.sinceBoot) {
                saturatedMinus(sinceBoot, start.sinceBoot)
            } else {
                maxOf(sinceBoot, saturatedMinus(wallClock, start.wallClock))
            }
            return saturatedMinus(scheduled, elapsed).coerceIn(0L, scheduled)
        }

        private fun saturatedMinus(a: Long, b: Long): Long = try {
            Math.subtractExact(a, b)
        } catch (_: ArithmeticException) {
            if (b < 0L) Long.MAX_VALUE else Long.MIN_VALUE
        }
    }
}

/**
 * A PIN attempt could not be written to the phone, most likely because its storage is full, so the PIN was not compared.
 * Nothing was removed. Screens ask the user to free some storage and to try again.
 */
class PinAttemptNotStoredException : Exception("The PIN attempt could not be stored")

/** The answer of [PinAttemptLimiter.start]. */
sealed interface PinAttempt {
    /** Too many wrong PINs: nothing may be compared for [remainingMillis]. */
    data class Delayed(val remainingMillis: Long) : PinAttempt

    /** The PIN counts as wrong in storage; it may now be compared. */
    class Counted internal constructor(internal val resets: Long) : PinAttempt
}
