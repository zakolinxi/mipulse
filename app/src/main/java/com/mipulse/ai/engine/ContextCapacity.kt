package com.mipulse.ai.engine

/** Admission estimate, not an allocation guarantee. All RAM/weight quantities are bytes. */
internal object ContextCapacity {
    val presets = listOf(2048, 4096, 8192, 16384, 32768, 65536)
    data class Limit(val candidate: Int, val reason: String)

    fun plan(requested: Int, trained: Int, before: Long, after: Long, weights: Long,
             threshold: Long, kvBytes: Long): Limit {
        val target = requested.coerceIn(1, presets.last())
        val modelCap = if (trained > 0) minOf(target, trained) else target
        // Pre-load estimate pays for all weight shards once. Post-load estimate
        // already reflects resident allocations: do NOT subtract the model again.
        val free = (minOf((before - weights).coerceAtLeast(0), after) - threshold - 256L*1024*1024).coerceAtLeast(0)
        val memoryCap = (free / kvBytes.coerceAtLeast(1)).coerceIn(512L,Int.MAX_VALUE.toLong()).toInt()
        val cap = minOf(modelCap, memoryCap)
        return Limit(if (cap >= 512 && cap < modelCap) cap / 256 * 256 else cap, when {
            cap < modelCap -> "当前可用内存"; modelCap < target -> "模型训练窗口"; else -> "按请求加载"
        })
    }
}
