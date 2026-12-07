package com.mipulse.ai.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mipulse.ai.data.ChatStore
import com.mipulse.ai.data.DownloadEvent
import com.mipulse.ai.data.LocalModel
import com.mipulse.ai.data.ModelCatalog
import com.mipulse.ai.data.ModelImporter
import com.mipulse.ai.data.ModelRepository
import com.mipulse.ai.data.ModelSpec
import com.mipulse.ai.data.Prefs
import com.mipulse.ai.data.Session
import com.mipulse.ai.data.SettingsStore
import com.mipulse.ai.data.StoredMsg
import com.mipulse.ai.engine.BudgetMode
import com.mipulse.ai.engine.ChatMsg
import com.mipulse.ai.engine.ContextEngine
import com.mipulse.ai.engine.ContextPlan
import com.mipulse.ai.engine.EngineConfig
import com.mipulse.ai.engine.EngineState
import com.mipulse.ai.engine.GenStats
import com.mipulse.ai.engine.InferenceEngine
import com.mipulse.ai.engine.OutputPlan
import com.mipulse.ai.engine.SocProfile
import com.mipulse.ai.engine.SocProfiler
import com.mipulse.ai.engine.TokenScheduler
import com.mipulse.ai.engine.GenerationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PlanInfo(
    val intent: String = "",
    val outputBudget: Int = 0,
    val promptTokens: Int = 0,
    val ctxBudget: Int = 0,
    val strategies: List<String> = emptyList(),
    val summary: String = "",
    val anchor: String = "",
    val rationale: String = "",
    val thermalTrimmed: Boolean = false
)

data class DownloadState(
    val specId: String,
    val receivedMb: Long = 0,
    val totalMb: Long = 0,
    val done: Boolean = false,
    val error: String? = null
)

data class ImportState(
    val name: String,
    val index: Int = 1,
    val count: Int = 1,
    val copiedMb: Long = 0,
    val totalMb: Long = 0
)

private const val MB = 1024L * 1024L

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val appContext = app.applicationContext
    private var busy=false // accessed on Main only
    private val diskMutex=Mutex()
    private var historyWritable=true
    val engine = InferenceEngine(app)
    private val settingsStore = SettingsStore(app)
    private val modelRepo = ModelRepository(app)
    private val chatStore = ChatStore(app)
    private val importer = ModelImporter(app, modelRepo.modelsDir)

    val soc: SocProfile = SocProfiler.detect(app)

    val prefs: StateFlow<Prefs> = settingsStore.flow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Prefs())

    private val _sessions = MutableStateFlow<List<Session>>(emptyList())
    val sessions: StateFlow<List<Session>> = _sessions

    private val _currentId = MutableStateFlow<String?>(null)
    val currentId: StateFlow<String?> = _currentId

    private val _generationStage = MutableStateFlow("")
    val generationStage: StateFlow<String> = _generationStage
    private val _streaming = MutableStateFlow("")
    val streaming: StateFlow<String> = _streaming

    private val _generating = MutableStateFlow(false)
    val generating: StateFlow<Boolean> = _generating

    private val _planInfo = MutableStateFlow<PlanInfo?>(null)
    val planInfo: StateFlow<PlanInfo?> = _planInfo

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast

    private val _thermal = MutableStateFlow(-1)
    val thermal: StateFlow<Int> = _thermal

    private val _localModels = MutableStateFlow<List<LocalModel>>(emptyList())
    val localModels: StateFlow<List<LocalModel>> = _localModels

    private val _downloads = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloads: StateFlow<Map<String, DownloadState>> = _downloads

    private val _import = MutableStateFlow<ImportState?>(null)
    val importProgress: StateFlow<ImportState?> = _import

    private val _bench = MutableStateFlow<GenStats?>(null)
    val bench: StateFlow<GenStats?> = _bench

    val catalog: List<ModelSpec> = ModelCatalog.all

    init {
        viewModelScope.launch {
            refreshLocalModels()
            val loaded = try { chatStore.load() } catch(e: ChatStore.RecoveredHistory) { toast(e.message ?: "已隔离损坏的历史"); emptyList() } catch(e: java.io.IOException) { historyWritable=false; toast("无法读取历史，已暂停写入：${e.message}"); emptyList() }
            if (loaded.isEmpty()) {
                _sessions.value = listOf(Session(title = "第一个对话"))
            } else {
                _sessions.value = loaded
            }
            _currentId.value = _sessions.value.firstOrNull()?.id

            // 首次进入：线程数与上下文按芯片画像给一组默认值
            settingsStore.initializeDeviceDefaults(soc.recommendedCtx(), soc.decodeThreads, soc.batchThreads)

            val auto = settingsStore.current().modelPath.ifEmpty {
                _localModels.value.firstOrNull { it.ready }?.path ?: ""
            }
            if (auto.isNotEmpty()) loadModel(auto, quiet = true)
        }
        viewModelScope.launch {
            while (true) {
                _thermal.value = SocProfiler.thermalStatus(appContext)
                delay(4000)
            }
        }
    }

    val currentSession: Session? get() = _sessions.value.firstOrNull { it.id == _currentId.value }

    fun clearToast() { _toast.value = null }

    private fun toast(msg: String) { _toast.value = msg }

    private suspend fun persist() {
        _sessions.value = _sessions.value.sortedByDescending { it.updated }
        if (historyWritable) diskMutex.withLock {
            try { chatStore.save(_sessions.value) } catch(e: java.io.IOException) { toast("会话未保存：${e.message}") }
        }
    }

    private suspend fun refreshLocalModels() {
        _localModels.value = withContext(Dispatchers.IO) { modelRepo.listLocal() }
    }

    // ── 模型 ────────────────────────────────────────────

    private fun exclusive(block: suspend () -> Unit) {
        if (busy) { toast("请等待当前操作完成"); return }
        busy=true
        viewModelScope.launch {
            try { block() } catch(e: CancellationException) { throw e }
            catch(e: Exception) { toast(e.message ?: "操作失败") } finally { busy=false }
        }
    }

    fun loadModel(path: String, quiet: Boolean = false) {
        exclusive {
            val cfg = settingsStore.current().toEngine()
            val r = engine.loadModel(path, cfg)
            r.onSuccess {
                settingsStore.update { it.copy(modelPath = path) }
                if (!quiet) toast("模型已就绪：${engine.modelDesc}")
            }.onFailure {
                toast("加载失败：${it.message}")
            }
        }
    }

    fun downloadModel(spec: ModelSpec) {
        if (_downloads.value[spec.id]?.let { !it.done && it.error == null } == true) return
        viewModelScope.launch {
            _downloads.value = _downloads.value + (spec.id to DownloadState(spec.id))
            modelRepo.download(spec).collect { ev ->
                when (ev) {
                    is DownloadEvent.Progress -> _downloads.value = _downloads.value +
                            (spec.id to DownloadState(spec.id, ev.receivedMb, ev.totalMb))
                    is DownloadEvent.Done -> {
                        _downloads.value = _downloads.value + (spec.id to DownloadState(spec.id, 1, 1, done = true))
                        refreshLocalModels()
                        toast("下载完成，可直接加载")
                    }
                    is DownloadEvent.Failed -> {
                        _downloads.value = _downloads.value +
                                (spec.id to DownloadState(spec.id, error = ev.msg))
                        toast(ev.msg)
                    }
                }
            }
        }
    }

    fun deleteLocal(path: String) {
        viewModelScope.launch {
            if (engine.loadedPath == path) { toast("请先切换模型再删除"); return@launch }
            withContext(Dispatchers.IO) { modelRepo.delete(path) }
            _downloads.value = _downloads.value.filterKeys { id -> catalog.none { it.id==id && java.io.File(path).name in it.allFiles } }
            refreshLocalModels()
        }
    }

    // ── 本地导入 ────────────────────────────────────────

    fun importFiles(uris: List<Uri>) {
        if (_import.value != null) return
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { importer.describe(uris) }
            if (entries.isEmpty()) {
                toast("没读到文件（授权可能已失效，请重新选择）")
                return@launch
            }
            runImport(entries)
        }
    }

    fun importFolder(treeUri: Uri) {
        if (_import.value != null) return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { importer.listFromTree(treeUri) }
            if (entries.isEmpty()) {
                toast("该目录下没有 .gguf 文件")
                return@launch
            }
            runImport(entries)
        }
    }

    private suspend fun runImport(entries: List<ModelImporter.Entry>) {
        if (_import.value != null) return
        var ok = 0
        entries.forEachIndexed { i, e ->
            _import.value = ImportState(
                name = e.name, index = i + 1, count = entries.size,
                copiedMb = 0, totalMb = if (e.size > 0) e.size / MB else 0
            )
            importer.copy(e) { copied, total ->
                _import.value = ImportState(
                    name = e.name, index = i + 1, count = entries.size,
                    copiedMb = copied / MB,
                    totalMb = if (total > 0) total / MB else 0
                )
            }.onSuccess { ok++ }.onFailure { toast("${e.name} 导入失败：${it.message}") }
        }
        _import.value = null
        refreshLocalModels()
        toast(if (ok > 0) "导入完成 $ok 个文件，可在下方「已下载」直接加载" else "导入失败")
    }

    // ── 会话 ────────────────────────────────────────────

    fun newSession() = exclusive {
        val s = Session()
        engine.switchSession(_currentId.value,s.id)
        _sessions.value = listOf(s) + _sessions.value
        select(s.id); persist()
    }

    private fun select(id: String) {
        _currentId.value=id; _streaming.value=""; _planInfo.value=null
    }

    fun switchTo(id: String) {
        if (id != _currentId.value) exclusive { engine.switchSession(_currentId.value,id); select(id) }
    }

    fun deleteSession(id: String) = exclusive {
        val remaining = _sessions.value.filterNot { it.id==id }.ifEmpty { listOf(Session()) }
        if (_currentId.value==id) { engine.switchSession(null,remaining.first().id); select(remaining.first().id) }
        _sessions.value=remaining; persist(); engine.forgetSessionCache(id)
    }

    fun renameSession(id: String, title: String) {
        _sessions.value=_sessions.value.map { if(it.id==id) it.copy(title=title) else it }
        viewModelScope.launch { persist() }
    }

    private fun append(id:String, role:String, text:String) {
        val now=System.currentTimeMillis()
        _sessions.value=_sessions.value.map { if(it.id!=id) it else it.copy(
            title=if(role=="user" && it.msgs.isEmpty()) text.take(14) else it.title,
            updated=now, msgs=it.msgs+StoredMsg(role,text,now)) }
    }

    fun send(text: String, accepted: () -> Unit = {}) {
        val input=text.trim()
        if(input.isEmpty()) return
        if(engine.state.value !is EngineState.Ready) { toast("请先加载模型"); return }
        val session=currentSession ?: return
        val p=prefs.value; val started=System.nanoTime()
        exclusive {
            _generationStage.value="正在整理上下文…"
            _generating.value=true; _streaming.value=""; _planInfo.value=null
            engine.beginTurn()
            try {
                if(!GenerationService.start(appContext)) toast("未能启动前台服务，请保持应用在前台")
                val hot=p.thermalGuard && SocProfiler.thermalStatus(appContext)>=android.os.PowerManager.THERMAL_STATUS_SEVERE
                val prepared=engine.prepare(p.systemPrompt,session.msgs.map { ChatMsg(it.role,it.content,ts=it.ts) },input,
                    p.jsonMode,p.fixedBudget,p.outputCap,p.temperature,hot,p.thinkingEnabled)
                val plan=prepared.plan; val out=prepared.output
                accepted(); append(session.id,"user",input)
                _planInfo.value=PlanInfo(out.intent.zh,out.maxTokens,plan.promptTokens,plan.budget,plan.strategies,
                    plan.summaryText,plan.anchorText,out.rationale,hot)
                persist()
                _generationStage.value="正在读取提示词…"
                val result=engine.generate(prepared,p.toEngine(),started, { _generationStage.value=it }) { _streaming.value=it }
                if(result.text.isNotEmpty()) append(session.id,"assistant",result.text)
                _generating.value=false; _streaming.value=""
                persist()
            } finally {
                GenerationService.stop(appContext); _streaming.value=""; _generating.value=false
            }
        }
    }

    fun stop() = engine.cancel()
    fun runBench() = exclusive {
        check(engine.state.value is EngineState.Ready) { "请先加载模型" }
        toast("跑分中（prefill 512 + decode 最多 64）…"); _bench.value=engine.bench()
    }

    override fun onCleared() { engine.close(); super.onCleared() }

    fun updatePrefs(transform: (Prefs) -> Prefs) {
        viewModelScope.launch { settingsStore.update(transform) }
    }

    fun applySocRecommendation() {
        updatePrefs {
            it.copy(
                nCtx = soc.recommendedCtx(),
                threads = soc.decodeThreads,
                batchThreads = soc.batchThreads,
                kvQ8 = true,
                flashAttn = true,
                mmap = true
            )
        }
        toast("已套用 8 Elite 推荐档：ctx=${soc.recommendedCtx()} 线程=${soc.decodeThreads}/${soc.batchThreads}")
    }

    fun reloadModelWithCurrentSettings() {
        val path = prefs.value.modelPath.ifEmpty { engine.loadedPath ?: "" }
        if (path.isEmpty()) { toast("还没有选择模型"); return }
        loadModel(path)
    }

    /** 把本轮策略拼成可复制的诊断文本，便于回帖/对比调参效果。 */
    fun planReport(): String {
        val p = _planInfo.value ?: return "尚无本轮记录"
        val stats = engine.lastStats.value
        return buildString {
            appendLine("设备：${soc.summary()}")
            appendLine("策略：${p.strategies.joinToString(" / ")}")
            appendLine("意图：${p.intent}｜输出预算 ${p.outputBudget}｜prompt ${p.promptTokens}/${p.ctxBudget}")
            if (p.thermalTrimmed) appendLine("温控降载：已生效（输出预算 ×0.6）")
            stats?.let {
                appendLine("TTFT ${"%.0f".format(it.ttftMs)}ms｜decode ${"%.1f".format(it.decodeTps)} tok/s｜前缀命中 ${"%.0f".format(it.cacheHitRate * 100)}%")
            }
            if (p.summary.isNotEmpty()) appendLine("摘要：\n${p.summary}")
            if (p.anchor.isNotEmpty()) appendLine("锚点：${p.anchor.take(80)}…")
        }
    }
}

fun Prefs.toEngine(): EngineConfig = EngineConfig(
    nCtx = nCtx,
    threads = threads,
    batchThreads = batchThreads,
    kvQ8 = kvQ8,
    flashAttn = flashAttn,
    mmap = mmap,
    lookupDecoding = lookupDecoding,
    lookupMaxN = lookupMaxN
)

/** 供 UI 侧读取计划摘要（不依赖 ViewModel 实例） */
fun ContextPlan.brief(): String = strategies.joinToString(" · ")
