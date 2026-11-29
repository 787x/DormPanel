package com.dormpanel.app.calendar

// Treat implausibly long server deadlines as bounded cooldowns.
internal const val MAX_COOLDOWN_MS = 30 * 24 * 60 * 60_000L

internal data class WebcalCooldown(
    val wallUntil: Long, val delay: Long, val elapsedUntil: Long, val boot: Int,
) {
    fun remaining(elapsed: Long, currentBoot: Int): Long {
        val bounded = delay.coerceIn(0, MAX_COOLDOWN_MS)
        return when {
            elapsedUntil == 0L -> 0
            (boot == currentBoot && boot >= 0) || ((boot < 0 || currentBoot < 0) && elapsed >= elapsedUntil - bounded) -> (elapsedUntil - elapsed).coerceIn(0, bounded)
            // Elapsed time since the new boot is a lower bound on time since the response.
            else -> (bounded - elapsed).coerceAtLeast(0)
        }
    }

    companion object {
        fun after(wall: Long, elapsed: Long, boot: Int, delay: Long): WebcalCooldown {
            val bounded = delay.coerceIn(0, MAX_COOLDOWN_MS)
            return WebcalCooldown(wall + bounded, bounded, elapsed + bounded, boot)
        }
    }
}

internal val StoredWebcal.cooldown: WebcalCooldown
    get() = WebcalCooldown(retryAt, retryDelay, retryElapsedAt, retryBoot)

internal fun webcalRefreshDelay(info: WebcalInfo, wall: Long, recovered: Boolean): Long {
    if (info.checkedAt <= 0 || info.checkedAt > wall) return 0
    val normal = webcalCheckDelay(info.minutes, info.failures)
    val delay = if (info.failures > 0 && recovered) minOf(normal, 60_000) else normal
    return (delay - (wall - info.checkedAt)).coerceAtLeast(0)
}

internal enum class WebcalCacheNotice(val label: String, val compact: String) {
    STALE("部分订阅缓存可能过期", "订阅缓存过期"),
    FAILED("部分订阅刷新失败，已保留有效缓存", "订阅刷新失败"),
    UNAVAILABLE("部分订阅缓存不可用", "订阅缓存不可用"),
}

internal fun WebcalInfo.cacheIsStale(now: Long): Boolean =
    automatic && (successAt <= 0 || successAt > now || now - successAt >= minutes * 60_000L)

internal fun webcalCacheNotice(sources: List<CalendarSourceInfo>, now: Long): WebcalCacheNotice? =
    sources.asSequence().filter { it.visible }.mapNotNull { source ->
        val info = source.webcal ?: return@mapNotNull null
        when {
            source.summary == null -> WebcalCacheNotice.UNAVAILABLE
            info.error != null -> WebcalCacheNotice.FAILED
            info.cacheIsStale(now) -> WebcalCacheNotice.STALE
            else -> null
        }
    }.maxOrNull()
