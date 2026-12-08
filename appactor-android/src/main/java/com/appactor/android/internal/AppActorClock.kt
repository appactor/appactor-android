package com.appactor.android.internal

import com.appactor.android.models.AppActorSubscriptionStatus
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Calibrated wall-clock source shared across response verification, entitlement expiration checks,
 * and offline disk cache TTL validation.
 */
internal object AppActorClock {
    internal const val MIN_PLAUSIBLE_EPOCH_SECONDS: Double = 1_577_836_800.0 // 2020-01-01T00:00:00Z
    internal const val MAX_PLAUSIBLE_EPOCH_SECONDS: Double = 4_102_444_800.0 // 2100-01-01T00:00:00Z

    @Volatile
    private var calibratedOffsetMillis: Long = 0L

    @Volatile
    private var deviceNowMillisProvider: () -> Long = System::currentTimeMillis

    internal fun currentTimeMillis(): Long = deviceNowMillisProvider() + calibratedOffsetMillis

    internal fun currentEpochSeconds(): Double = currentTimeMillis() / 1000.0

    internal fun calibrateToEpochSeconds(serverEpochSeconds: Double): Boolean {
        if (!serverEpochSeconds.isFinite()) return false
        if (serverEpochSeconds !in MIN_PLAUSIBLE_EPOCH_SECONDS..MAX_PLAUSIBLE_EPOCH_SECONDS) {
            return false
        }
        val serverMillis = (serverEpochSeconds * 1000.0).roundToLong()
        calibratedOffsetMillis = serverMillis - deviceNowMillisProvider()
        return true
    }

    internal fun parseHttpDateEpochSeconds(headerValue: String?): Double? {
        val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val instant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            instant.toEpochMilli() / 1000.0
        }.getOrNull()
    }

    internal fun parseIso8601Millis(value: String?): Long? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }

    internal fun isEntitledAt(
        storedIsActive: Boolean,
        expirationDate: String?,
        gracePeriodExpiresAt: String? = null,
        subscriptionStatus: AppActorSubscriptionStatus? = null,
        nowMillis: Long = currentTimeMillis(),
    ): Boolean {
        if (!storedIsActive) return false
        val expiresMillis = parseIso8601Millis(expirationDate)
        val graceMillis = parseIso8601Millis(gracePeriodExpiresAt)
        val effectiveExpiresMillis = when {
            subscriptionStatus == AppActorSubscriptionStatus.GracePeriod && graceMillis != null ->
                expiresMillis?.let { max(it, graceMillis) } ?: graceMillis
            else -> expiresMillis
        } ?: return true
        return effectiveExpiresMillis > nowMillis
    }

    internal fun resetForTests() {
        calibratedOffsetMillis = 0L
        deviceNowMillisProvider = System::currentTimeMillis
    }

    internal fun setClockForTests(provider: () -> Long, offsetMillis: Long = 0L) {
        deviceNowMillisProvider = provider
        calibratedOffsetMillis = offsetMillis
    }
}
