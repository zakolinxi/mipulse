package com.mipulse.ai.engine

/**
 * llama.cpp 的 JNI 门面。所有耗时调用都必须跑在专用线程（见 InferenceEngine）。
 */
object LlamaBridge {

    init {
        System.loadLibrary("mipulse")
    }

    /** 流式回调。onPiece 返回 false 即中止生成。 */
    interface TokenSink {
        fun onPiece(text: String): Boolean
        fun onPhase(phase: Int, info: String)
        /** stats = [prefillMs, decodeMs, promptTokens, genTokens, cachedTokens] */
        fun onDone(stats: DoubleArray, reason: Int)
    }

    const val REASON_EOG = 0
    const val REASON_MAX = 1
    const val REASON_STOP = 2
    const val REASON_CANCEL = 3
    const val REASON_ERROR = 4

    external fun nativeBackendInfo(): String
    external fun nativeLoadModel(path: String, nGpuLayers: Int, useMmap: Boolean, useMlock: Boolean): Long
    external fun nativeFreeModel(h: Long)
    external fun nativeModelDesc(h: Long): String
    external fun nativeModelBytes(h: Long): Long
    external fun nativeModelCtxTrain(h: Long): Int
    external fun nativeModelLayers(h: Long): Int

    external fun nativeCreateSession(
        model: Long, nCtx: Int, nThreads: Int, nThreadsBatch: Int,
        nBatch: Int, nUbatch: Int, kvType: Int, flashAttn: Boolean
    ): Long

    external fun nativeFreeSession(s: Long)
    external fun nativeClearCancel(s: Long)
    external fun nativeKvBytesPerToken(model: Long, q8: Boolean): Long
    external fun nativeCancel(s: Long)
    external fun nativeResetSession(s: Long)
    external fun nativeSessionCapacity(s: Long): Int
    external fun nativeCachedTokens(s: Long): Int

    external fun nativeTokenize(s: Long, text: String, addSpecial: Boolean): IntArray
    external fun nativeTokenCount(s: Long, text: String, addSpecial: Boolean): Int
    external fun nativeDetokenize(s: Long, ids: IntArray): String
    external fun nativeApplyChatTemplate(
        s: Long, roles: Array<String>, contents: Array<String>, addAss: Boolean, thinking: Boolean
    ): String

    external fun nativeEvalPrompt(s: Long, ids: IntArray): Int
    external fun nativeGenerate(
        s: Long, promptIds: IntArray?, cfg: DoubleArray,
        grammar: String?, stops: Array<String>?, sink: TokenSink
    )

    external fun nativeSaveState(s: Long, path: String): Boolean
    external fun nativeLoadState(s: Long, path: String): Boolean
}

/** 采样参数。字段顺序与 native 端 CfgIdx 严格对应，勿调整。 */
data class GenConfig(
    val maxTokens: Int = 256,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.9f,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.08f,
    val repeatLastN: Int = 128,
    val seed: Int = -1,
    val lookupDecoding: Boolean = false,
    val lookupMaxN: Int = 8
) {
    fun toNative(): DoubleArray = doubleArrayOf(
        maxTokens.toDouble(), temperature.toDouble(), topK.toDouble(), topP.toDouble(),
        minP.toDouble(), repeatPenalty.toDouble(), repeatLastN.toDouble(), seed.toDouble(),
        if (lookupDecoding) 1.0 else 0.0, lookupMaxN.toDouble()
    )
}

data class GenStats(
    val prefillMs: Double,
    val decodeMs: Double,
    val promptTokens: Int,
    val genTokens: Int,
    val cachedTokens: Int,
    val reason: Int,
    val ttftMs: Double = Double.NaN
) {
    val ttftLabel: String get() = if(ttftMs.isFinite()) "%.0fms".format(ttftMs) else "—"
    val prefillTps: Double get() = if (prefillMs > 0) promptTokens.minus(cachedTokens) * 1000.0 / prefillMs else 0.0
    val decodeTps: Double get() = if (decodeMs > 0) genTokens * 1000.0 / decodeMs else 0.0
    val cacheHitRate: Double get() = if (promptTokens > 0) cachedTokens.toDouble() / promptTokens else 0.0
}
