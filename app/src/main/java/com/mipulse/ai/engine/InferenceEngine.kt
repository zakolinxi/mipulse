package com.mipulse.ai.engine

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

sealed interface EngineState {
    data object Idle : EngineState
    data class Loading(val msg: String) : EngineState
    data class Ready(val desc: String, val nCtx: Int, val threads: Int, val requestedCtx: Int, val trainCtx: Int, val limit: String) : EngineState
    data class Error(val msg: String) : EngineState
}

data class EngineConfig(
    val nCtx: Int = 4096,
    val threads: Int = 6,
    val batchThreads: Int = 8,
    val nBatch: Int = 512,
    val nUbatch: Int = 256,
    val kvQ8: Boolean = true,
    val flashAttn: Boolean = true,
    val mmap: Boolean = true,
    val mlock: Boolean = false,
    val lookupDecoding: Boolean = false,
    val lookupMaxN: Int = 8
)

data class GenResult(
    val text: String,
    val stats: GenStats,
    val cancelled: Boolean
)

class InferenceEngine(private val appContext: Context) {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mipulse-infer").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val worker = executor.asCoroutineDispatcher()
    private val handleLock = Any()
    private var activeGeneration = 0L
    private var activeConfig = EngineConfig()
    private var cacheNamespace = ""

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state

    private val _lastStats = MutableStateFlow<GenStats?>(null)
    val lastStats: StateFlow<GenStats?> = _lastStats

    private var modelHandle = 0L
    private var sessionHandle = 0L
    private val counts = android.util.LruCache<String,Int>(512)
    private var counter: TokenCounter = HeuristicCounter
    private val cancelled = AtomicBoolean(false)

    var loadedPath: String? = null
        private set
    var modelDesc: String = ""
        private set
    var nCtxActual: Int = 0
        private set

    val backendInfo: String by lazy { runCatching { LlamaBridge.nativeBackendInfo() }.getOrElse { "native 未加载" } }

    fun beginTurn() { cancelled.set(false) }
    fun close() {
        cancel()
        executor.execute { try { unloadInternal() } finally { worker.close() } }
    }

    suspend fun loadModel(path: String, cfg: EngineConfig): Result<Unit> = withContext(worker) {
        runCatching {
            unloadInternal()
            _state.value = EngineState.Loading("装载权重…")
            val file = File(path)
            require(file.exists() && file.length() > 0) { "模型文件不存在：$path" }

            val am = appContext.getSystemService(android.app.ActivityManager::class.java)
            fun memory() = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
            val before = memory()
            val t0 = System.currentTimeMillis()
            modelHandle = LlamaBridge.nativeLoadModel(path, 0, cfg.mmap, cfg.mlock)
            check(modelHandle != 0L) { "权重加载失败（格式不受支持或内存不足）" }

            val trainCtx = LlamaBridge.nativeModelCtxTrain(modelHandle)
            val after = memory()
            val q8 = cfg.kvQ8 && cfg.flashAttn
            val capacity = ContextCapacity.plan(cfg.nCtx, trainCtx, before.availMem, after.availMem,
                LlamaBridge.nativeModelBytes(modelHandle), maxOf(before.threshold,after.threshold),
                LlamaBridge.nativeKvBytesPerToken(modelHandle,q8))
            var ctxSize = capacity.candidate
            modelDesc = LlamaBridge.nativeModelDesc(modelHandle)

            _state.value = EngineState.Loading("创建推理上下文 $ctxSize …")
            while (true) {
                sessionHandle = LlamaBridge.nativeCreateSession(modelHandle,ctxSize,cfg.threads,cfg.batchThreads,
                    cfg.nBatch,cfg.nUbatch,if (q8) 8 else 16,cfg.flashAttn)
                if (sessionHandle != 0L || ctxSize <= 512) break
                ctxSize = maxOf(512,(ctxSize/2)/256*256)
            }
            activeConfig = cfg.copy(kvQ8=q8)
            cacheNamespace = java.util.UUID.randomUUID().toString() // only the same live weights/config can restore
            check(sessionHandle != 0L) { "上下文创建失败（n_ctx=$ctxSize 可能超出可用内存）" }

            nCtxActual = minOf(ctxSize,LlamaBridge.nativeSessionCapacity(sessionHandle))
            loadedPath = path
            counter = TokenCounter { text -> counts.get(text) ?: LlamaBridge.nativeTokenCount(sessionHandle,text,false).also { if (text.length <= 8192) counts.put(text,it) } }
            _state.value = EngineState.Ready(modelDesc, nCtxActual, cfg.threads, cfg.nCtx, trainCtx,
                if (ctxSize < capacity.candidate) "内存分配回退" else capacity.reason)
            android.util.Log.i("MiPulse", "model ready in ${System.currentTimeMillis() - t0}ms: $modelDesc")
            Unit
        }.onFailure { e ->
            unloadInternal()
            _state.value = EngineState.Error(e.message ?: "未知错误")
        }
    }

    suspend fun unload() = withContext(worker) { unloadInternal() }

    private fun unloadInternal() {
        _lastStats.value=null
        if (sessionHandle != 0L) { LlamaBridge.nativeFreeSession(sessionHandle); sessionHandle = 0L }
        if (modelHandle != 0L) { LlamaBridge.nativeFreeModel(modelHandle); modelHandle = 0L }
        counts.evictAll()
        loadedPath = null
        nCtxActual = 0
        counter = HeuristicCounter
        if (_state.value !is EngineState.Error) _state.value = EngineState.Idle
    }

    private fun encodeMessages(messages: List<ChatMsg>, thinking: Boolean): String {
        val roles = messages.map { it.role }.toTypedArray()
        val contents = messages.map { it.content }.toTypedArray()
        return LlamaBridge.nativeApplyChatTemplate(sessionHandle, roles, contents, true, thinking)
    }

    data class Prepared(val plan: ContextPlan, val output: OutputPlan, val ids: IntArray, val modelInstance: String, val startsInThought: Boolean)
    suspend fun prepare(system: String, history: List<ChatMsg>, input: String, json: Boolean, fixed: Boolean,
                        cap: Int, temp: Float, hot: Boolean, thinking: Boolean): Prepared = withContext(worker) {
        check(sessionHandle != 0L) { "未加载模型" }
        var startsInThought = false
        var lastMessages: List<ChatMsg>? = null
        var lastIds = IntArray(0)
        fun ids(msgs: List<ChatMsg>): IntArray {
            if (msgs == lastMessages) return lastIds
            val rendered = encodeMessages(msgs, thinking && !json)
            startsInThought = AnswerStream.startsInThought(rendered)
            // A fixed reasoning-only template can prefill an opener even when disabled.
            // JSON grammar starts at byte zero, so put it in the final-answer channel first.
            val prompt = if (json && startsInThought) {
                startsInThought = false
                rendered + "\n</think>\n\n"
            } else rendered
            lastIds = LlamaBridge.nativeTokenize(sessionHandle,prompt,false)
            lastMessages = msgs
            return lastIds
        }
        val minimal = ids(listOf(ChatMsg("system",system),ChatMsg("user",input))).size
        val output = TokenScheduler(counter).plan(input,json,if(fixed) BudgetMode.FIXED else BudgetMode.AUTO,
            cap,nCtxActual-minimal,temp).let { if(hot) it.copy(maxTokens=maxOf(1,(it.maxTokens*.6).toInt())) else it }
        val plan = ContextEngine(counter,nCtxActual) { msgs -> ids(msgs).size }
            .plan(system,history,input,output.maxTokens)
        val chosen = ids(plan.messages)
        check(chosen.size == plan.promptTokens) { "上下文计数与实际模板不一致" }
        Prepared(plan,output,chosen,cacheNamespace,startsInThought)
    }

    suspend fun generate(turn: Prepared, config: EngineConfig, started: Long, onStage: (String) -> Unit, onText: (String) -> Unit): GenResult = withContext(worker) {
        check(turn.modelInstance == cacheNamespace && sessionHandle != 0L) { "模型已切换，请重试" }
        val output = turn.output
        val ids = turn.ids
        var firstMs = Double.NaN
        val cfg = GenConfig(
            maxTokens = output.maxTokens,
            temperature = output.temperature,
            seed = -1,
            lookupDecoding = config.lookupDecoding && output.temperature <= 0.45f,
            lookupMaxN = config.lookupMaxN
        ).toNative()

        val answer = AnswerStream(turn.startsInThought, json = output.grammar != null)
        val live = LiveAnswer(publish=onText)
        var reportedThought = false
        var stats = GenStats(0.0, 0.0, ids.size, 0, 0, LlamaBridge.REASON_ERROR)

        val sink = object : LlamaBridge.TokenSink {
            override fun onPiece(text: String): Boolean {
                if (cancelled.get()) return false
                val visible = answer.accept(text)
                if (visible.isNotEmpty()) {
                    if (firstMs.isNaN() && visible.isNotBlank()) firstMs=(System.nanoTime()-started)/1e6
                    live.append(visible)
                } else if (!reportedThought && answer.sawThought && live.length == 0) {
                    reportedThought = true; onStage("模型正在思考，等待正文…")
                }
                return true
            }

            override fun onPhase(phase: Int, info: String) {
                if (phase == 1) onStage("正在生成回答…")
            }

            override fun onDone(s: DoubleArray, reason: Int) {
                stats = GenStats(
                    prefillMs = s.getOrElse(0) { 0.0 },
                    decodeMs = s.getOrElse(1) { 0.0 },
                    promptTokens = s.getOrElse(2) { 0.0 }.toInt(),
                    genTokens = s.getOrElse(3) { 0.0 }.toInt(),
                    cachedTokens = s.getOrElse(4) { 0.0 }.toInt(),
                    reason = reason, ttftMs=firstMs
                )
            }
        }

        synchronized(handleLock) {
            if (cancelled.get()) throw CancellationException("生成已取消")
            LlamaBridge.nativeClearCancel(sessionHandle)
            activeGeneration=sessionHandle
        }
        try { LlamaBridge.nativeGenerate(sessionHandle,ids,cfg,output.grammar,output.stopStrings.toTypedArray(),sink) }
        finally { synchronized(handleLock) { activeGeneration=0L } }
        answer.finish()
        val finalText = live.finish().trim()
        _lastStats.value = stats
        check(stats.reason != LlamaBridge.REASON_ERROR) { "推理失败，未保存不完整的回答" }
        if (stats.reason != LlamaBridge.REASON_CANCEL && answer.sawThought && finalText.isBlank()) {
            error("模型未给出最终回答，思考内容未显示或保存。请增加输出预算或更换模型。")
        }
        if (output.grammar != null) {
            if (stats.reason == LlamaBridge.REASON_CANCEL) throw CancellationException("JSON 生成已取消")
            val valid = runCatching { Json.parseToJsonElement(finalText) is JsonObject }.getOrDefault(false)
            check(valid) { "JSON 不完整：请增大输出预算后重试，未保存为成功回答" }
        }
        GenResult(
            text = finalText,
            stats = stats,
            cancelled = stats.reason == LlamaBridge.REASON_CANCEL
        )
    }

    fun cancel() {
        cancelled.set(true)
        synchronized(handleLock) { if (activeGeneration != 0L) LlamaBridge.nativeCancel(activeGeneration) }
    }

    suspend fun switchSession(prev: String?, next: String) = withContext(worker) {
        if(sessionHandle == 0L) return@withContext
        _lastStats.value=null
        val dir=File(appContext.cacheDir,"kv-v2").apply { mkdirs() }
        fun path(id:String) = File(dir,"$cacheNamespace-${java.util.UUID.fromString(id)}.bin")
        if(prev != null && LlamaBridge.nativeCachedTokens(sessionHandle) in 1..2048) {
            val dst=path(prev); val tmp=File(dir,dst.name+".tmp")
            try { if (LlamaBridge.nativeSaveState(sessionHandle,tmp.path)) tmp.renameTo(dst) } finally { tmp.delete() }
        }
        val files=dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var bytes=0L
        for(f in files) {
            if(!f.name.startsWith(cacheNamespace) || bytes+f.length()>128L*1024*1024) f.delete() else bytes+=f.length()
        }
        LlamaBridge.nativeResetSession(sessionHandle)
        val dst=path(next)
        if(dst.isFile && !LlamaBridge.nativeLoadState(sessionHandle,dst.path)) {
            dst.delete(); LlamaBridge.nativeResetSession(sessionHandle)
        }
    }

    suspend fun forgetSessionCache(id: String) = withContext(worker) {
        val uuid=java.util.UUID.fromString(id).toString()
        File(appContext.cacheDir,"kv-v2").listFiles().orEmpty().filter { it.name.endsWith("-$uuid.bin") }.forEach { it.delete() }
        File(File(appContext.filesDir,"kv"),"$uuid.bin").delete() // legacy snapshot
    }

    /** 诊断页跑分：纯 prefill 吞吐 + 纯 decode 吞吐，用来验证调参是否真的有效。 */
    suspend fun bench(prefillTokens: Int = 512, decodeTokens: Int = 64): GenStats = withContext(worker) {
        if (sessionHandle == 0L) return@withContext GenStats(0.0, 0.0, 0, 0, 0, LlamaBridge.REASON_ERROR)
        val c=activeConfig
        val tmp=LlamaBridge.nativeCreateSession(modelHandle,minOf(nCtxActual,prefillTokens+decodeTokens+16),c.threads,c.batchThreads,
            c.nBatch,c.nUbatch,if(c.kvQ8) 8 else 16,c.flashAttn)
        check(tmp != 0L) { "无法分配独立跑分上下文" }
        try {
        val started=System.nanoTime(); var first=Double.NaN
        val seedText = buildString {
            repeat(prefillTokens / 4) { append("小米澎湃系统性能测试样本文本。") }
        }
        val encoded = LlamaBridge.nativeTokenize(tmp, seedText, true)
        require(encoded.isNotEmpty() && nCtxActual >= prefillTokens+decodeTokens+2) { "上下文太小，无法运行标准跑分" }
        val ids=IntArray(prefillTokens) { encoded[it % encoded.size] }
        var stats = GenStats(0.0, 0.0, 0, 0, 0, LlamaBridge.REASON_ERROR)
        val sink = object : LlamaBridge.TokenSink {
            override fun onPiece(text: String): Boolean { if(first.isNaN()) first=(System.nanoTime()-started)/1e6; return true }
            override fun onPhase(phase: Int, info: String) = Unit
            override fun onDone(s: DoubleArray, reason: Int) {
                stats = GenStats(
                    s.getOrElse(0) { 0.0 }, s.getOrElse(1) { 0.0 },
                    s.getOrElse(2) { 0.0 }.toInt(), s.getOrElse(3) { 0.0 }.toInt(),
                    s.getOrElse(4) { 0.0 }.toInt(), reason
                )
            }
        }
        val cfg = GenConfig(maxTokens = decodeTokens, temperature = 0.2f).toNative()
        LlamaBridge.nativeGenerate(tmp, ids, cfg, null, emptyArray(), sink)
        check(stats.reason != LlamaBridge.REASON_ERROR) { "跑分失败" }
        stats.copy(ttftMs=first)
        } finally { LlamaBridge.nativeFreeSession(tmp) }
    }
}
