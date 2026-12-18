package io.github.warleysr.dechainer.security

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Custom in-app 3x3 pattern authentication manager, completely independent of Android's system
 * password, PIN, or biometrics.
 *
 * Stores only a salted `PBKDF2WithHmacSHA256` hash and enforces persisted monotonic exponential
 * cooldowns (`30s` -> `2m` -> `10m`) after 5 failed attempts.
 */
object PatternAuthManager {

    const val PREFS_NAME = "pattern_auth_prefs"

    const val MIN_PATTERN_LENGTH = 4
    const val MIN_DOT_INDEX = 0
    const val MAX_DOT_INDEX = 8
    const val MAX_FAILED_ATTEMPTS = 5

    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_LENGTH_BITS = 256
    private const val SALT_LENGTH_BYTES = 16

    val COOLDOWN_STEPS_MS = listOf(
        30_000L,  // 5th failure: 30 seconds
        120_000L, // 6th failure: 2 minutes
        600_000L  // 7th+ failure: 10 minutes
    )

    private const val KEY_SALT = "pattern_salt"
    private const val KEY_HASH = "pattern_hash"
    private const val KEY_EXPLICITLY_DISABLED = "pattern_explicitly_disabled"
    private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
    private const val KEY_LOCKOUT_TARGET_MS = "lockout_target_ms"
    private const val KEY_LOCKOUT_ACCUMULATED_MS = "lockout_accumulated_ms"
    private const val KEY_LOCKOUT_LAST_ELAPSED_MS = "lockout_last_elapsed_ms"
    private const val KEY_LOCKOUT_LAST_BOOT_COUNT = "lockout_last_boot_count"

    @Volatile
    var timeSource: TimeSource = SystemTimeSource

    private val secureRandom = SecureRandom()

    sealed interface VerifyResult {
        data object Success : VerifyResult
        data object NotConfigured : VerifyResult
        data class Failed(val failedAttempts: Int, val cooldownMs: Long) : VerifyResult
        data class LockedOut(val remainingMs: Long, val failedAttempts: Int) : VerifyResult
    }

    sealed interface ChangeResult {
        data object Success : ChangeResult
        data object InvalidPattern : ChangeResult
        data class AuthRequired(val verifyResult: VerifyResult?) : ChangeResult
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isValidPattern(dots: List<Int>): Boolean {
        if (dots.size < MIN_PATTERN_LENGTH) return false
        if (dots.any { it !in MIN_DOT_INDEX..MAX_DOT_INDEX }) return false
        return dots.distinct().size == dots.size
    }

    @Synchronized
    fun isPatternSet(context: Context): Boolean {
        val p = prefs(context)
        return !p.getString(KEY_SALT, null).isNullOrEmpty() &&
            !p.getString(KEY_HASH, null).isNullOrEmpty()
    }

    @Synchronized
    fun isExplicitlyDisabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_EXPLICITLY_DISABLED, false)
    }

    @Synchronized
    fun getFailedAttempts(context: Context): Int {
        return prefs(context).getInt(KEY_FAILED_ATTEMPTS, 0)
    }

    @Synchronized
    fun getCooldownRemainingMs(context: Context): Long {
        val appContext = context.applicationContext
        val p = prefs(appContext)
        val targetMs = p.getLong(KEY_LOCKOUT_TARGET_MS, 0L)
        if (targetMs <= 0L) return 0L

        val nowElapsed = timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowBoot = timeSource.bootCount(appContext)
        val lastElapsed = p.getLong(KEY_LOCKOUT_LAST_ELAPSED_MS, -1L)
        val lastBoot = p.getInt(KEY_LOCKOUT_LAST_BOOT_COUNT, -1)

        val rebooted = lastElapsed >= 0L &&
            ((lastBoot != -1 && nowBoot != -1 && nowBoot != lastBoot) || nowElapsed < lastElapsed)
        val delta = when {
            lastElapsed < 0L -> 0L
            rebooted -> nowElapsed
            else -> (nowElapsed - lastElapsed).coerceAtLeast(0L)
        }

        val accumulated = p.getLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L) + delta
        val remaining = (targetMs - accumulated).coerceAtLeast(0L)

        p.edit(commit = true) {
            if (remaining <= 0L) {
                putLong(KEY_LOCKOUT_TARGET_MS, 0L)
                putLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L)
                putLong(KEY_LOCKOUT_LAST_ELAPSED_MS, nowElapsed)
                putInt(KEY_LOCKOUT_LAST_BOOT_COUNT, nowBoot)
            } else {
                putLong(KEY_LOCKOUT_ACCUMULATED_MS, accumulated)
                putLong(KEY_LOCKOUT_LAST_ELAPSED_MS, nowElapsed)
                putInt(KEY_LOCKOUT_LAST_BOOT_COUNT, nowBoot)
            }
        }
        return remaining
    }

    @Synchronized
    fun setPattern(context: Context, dots: List<Int>): Boolean {
        if (!isValidPattern(dots)) return false
        val appContext = context.applicationContext
        val salt = ByteArray(SALT_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
        val hash = pbkdf2Hash(dots, salt)

        prefs(appContext).edit(commit = true) {
            putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
            putBoolean(KEY_EXPLICITLY_DISABLED, false)
            putInt(KEY_FAILED_ATTEMPTS, 0)
            putLong(KEY_LOCKOUT_TARGET_MS, 0L)
            putLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L)
        }
        return true
    }

    @Synchronized
    fun clearPattern(context: Context, markExplicitlyDisabled: Boolean = true) {
        val appContext = context.applicationContext
        prefs(appContext).edit(commit = true) {
            remove(KEY_SALT)
            remove(KEY_HASH)
            putBoolean(KEY_EXPLICITLY_DISABLED, markExplicitlyDisabled)
            putInt(KEY_FAILED_ATTEMPTS, 0)
            putLong(KEY_LOCKOUT_TARGET_MS, 0L)
            putLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L)
        }
    }

    @Synchronized
    fun verify(context: Context, dots: List<Int>): VerifyResult {
        val appContext = context.applicationContext
        val p = prefs(appContext)
        val saltB64 = p.getString(KEY_SALT, null)
        val hashB64 = p.getString(KEY_HASH, null)
        if (saltB64.isNullOrEmpty() || hashB64.isNullOrEmpty()) {
            return VerifyResult.NotConfigured
        }

        val activeCooldown = getCooldownRemainingMs(appContext)
        if (activeCooldown > 0L) {
            return VerifyResult.LockedOut(activeCooldown, getFailedAttempts(appContext))
        }

        val salt = runCatching { Base64.decode(saltB64, Base64.NO_WRAP) }.getOrNull()
        val expectedHash = runCatching { Base64.decode(hashB64, Base64.NO_WRAP) }.getOrNull()
        if (salt == null || expectedHash == null) {
            return VerifyResult.NotConfigured
        }

        val candidateHash = pbkdf2Hash(dots, salt)
        if (MessageDigest.isEqual(expectedHash, candidateHash)) {
            p.edit(commit = true) {
                putInt(KEY_FAILED_ATTEMPTS, 0)
                putLong(KEY_LOCKOUT_TARGET_MS, 0L)
                putLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L)
            }
            return VerifyResult.Success
        }

        val nextAttempts = p.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
        val cooldownMs = cooldownForAttempts(nextAttempts)
        val nowElapsed = timeSource.elapsedRealtime().coerceAtLeast(0L)
        val nowBoot = timeSource.bootCount(appContext)

        p.edit(commit = true) {
            putInt(KEY_FAILED_ATTEMPTS, nextAttempts)
            if (cooldownMs > 0L) {
                putLong(KEY_LOCKOUT_TARGET_MS, cooldownMs)
                putLong(KEY_LOCKOUT_ACCUMULATED_MS, 0L)
                putLong(KEY_LOCKOUT_LAST_ELAPSED_MS, nowElapsed)
                putInt(KEY_LOCKOUT_LAST_BOOT_COUNT, nowBoot)
            }
        }
        return VerifyResult.Failed(nextAttempts, cooldownMs)
    }

    @Synchronized
    fun changePattern(
        context: Context,
        currentDots: List<Int>?,
        newDots: List<Int>
    ): ChangeResult {
        if (!isValidPattern(newDots)) return ChangeResult.InvalidPattern
        val appContext = context.applicationContext
        if (!isPatternSet(appContext)) {
            setPattern(appContext, newDots)
            return ChangeResult.Success
        }

        if (DelayLockManager.isUnlocked(appContext, DelayLockManager.KEY_PATTERN_RESET)) {
            setPattern(appContext, newDots)
            DelayLockManager.consumeUnlock(appContext, DelayLockManager.KEY_PATTERN_RESET)
            return ChangeResult.Success
        }

        if (currentDots == null) return ChangeResult.AuthRequired(null)
        return when (val vr = verify(appContext, currentDots)) {
            VerifyResult.Success -> {
                setPattern(appContext, newDots)
                ChangeResult.Success
            }
            else -> ChangeResult.AuthRequired(vr)
        }
    }

    @Synchronized
    fun disablePattern(
        context: Context,
        currentDots: List<Int>?
    ): ChangeResult {
        val appContext = context.applicationContext
        if (!isPatternSet(appContext)) {
            clearPattern(appContext, markExplicitlyDisabled = true)
            return ChangeResult.Success
        }

        if (DelayLockManager.isUnlocked(appContext, DelayLockManager.KEY_PATTERN_RESET)) {
            clearPattern(appContext, markExplicitlyDisabled = true)
            DelayLockManager.consumeUnlock(appContext, DelayLockManager.KEY_PATTERN_RESET)
            return ChangeResult.Success
        }

        if (currentDots == null) return ChangeResult.AuthRequired(null)
        return when (val vr = verify(appContext, currentDots)) {
            VerifyResult.Success -> {
                clearPattern(appContext, markExplicitlyDisabled = true)
                ChangeResult.Success
            }
            else -> ChangeResult.AuthRequired(vr)
        }
    }

    @Synchronized
    fun resetForTest(context: Context) {
        prefs(context).edit(commit = true) { clear() }
        timeSource = SystemTimeSource
    }

    fun cooldownForAttempts(attempts: Int): Long {
        if (attempts < MAX_FAILED_ATTEMPTS) return 0L
        val index = (attempts - MAX_FAILED_ATTEMPTS).coerceAtMost(COOLDOWN_STEPS_MS.lastIndex)
        return COOLDOWN_STEPS_MS[index]
    }

    private fun pbkdf2Hash(dots: List<Int>, salt: ByteArray): ByteArray {
        val chars = dots.joinToString("-").toCharArray()
        val spec = PBEKeySpec(chars, salt, PBKDF2_ITERATIONS, PBKDF2_KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
