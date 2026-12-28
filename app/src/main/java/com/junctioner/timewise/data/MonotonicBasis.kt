package com.junctioner.timewise.data

/**
 * [UsageSessionEntity.monotonicBasis] 的编解码器。
 *
 * 格式：严格 JSON 对象 `{"startElapsedMs":<Long>,"endElapsedMs":<Long|null>,"accumulatedSeconds":<Long>}`
 * - startElapsedMs：当前计时段起点 SystemClock.elapsedRealtime() 毫秒，>= 0。
 * - endElapsedMs：当前计时段终点 SystemClock.elapsedRealtime() 毫秒，>= startElapsedMs；活跃段为 null。
 * - accumulatedSeconds：此前已确认的累计秒数（用于可验证的中断恢复，PRD 6.3），>= 0。
 *
 * 会话有效秒数 = accumulatedSeconds + max(0, (endElapsedMs - startElapsedMs) / 1000)。
 * 不依赖 org.json，便于 JVM 单测直接验证格式契约。
 */
data class MonotonicBasis(
    val startElapsedMs: Long,
    val endElapsedMs: Long? = null,
    val accumulatedSeconds: Long = 0
) {
    init {
        require(startElapsedMs >= 0) { "startElapsedMs must be non-negative" }
        require(endElapsedMs == null || endElapsedMs >= startElapsedMs) { "endElapsedMs must be >= startElapsedMs" }
        require(accumulatedSeconds >= 0) { "accumulatedSeconds must be non-negative" }
    }

    val elapsedSeconds: Long?
        get() = endElapsedMs?.let { accumulatedSeconds + (it - startElapsedMs) / 1000 }

    fun encode(): String =
        "{\"startElapsedMs\":$startElapsedMs,\"endElapsedMs\":${endElapsedMs ?: "null"},\"accumulatedSeconds\":$accumulatedSeconds}"

    companion object {
        private val FORMAT = Regex(
            "^\\{\"startElapsedMs\":(\\d+),\"endElapsedMs\":(null|\\d+),\"accumulatedSeconds\":(\\d+)\\}$"
        )

        fun decode(raw: String): MonotonicBasis {
            val match = FORMAT.matchEntire(raw) ?: throw IllegalArgumentException("Invalid monotonic_basis JSON: $raw")
            val start = match.groupValues[1].toLongOrNull()
                ?: throw IllegalArgumentException("startElapsedMs overflow: $raw")
            val end = if (match.groupValues[2] == "null") null else match.groupValues[2].toLongOrNull()
                ?: throw IllegalArgumentException("endElapsedMs overflow: $raw")
            val accumulated = match.groupValues[3].toLongOrNull()
                ?: throw IllegalArgumentException("accumulatedSeconds overflow: $raw")
            return MonotonicBasis(start, end, accumulated)
        }
    }
}
