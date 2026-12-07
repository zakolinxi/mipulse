package com.mipulse.ai.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.ds: DataStore<Preferences> by preferencesDataStore("mipulse_settings")

data class Prefs(
    val modelPath: String = "",
    val nCtx: Int = 4096,
    val threads: Int = 6,
    val batchThreads: Int = 8,
    val kvQ8: Boolean = true,
    val flashAttn: Boolean = true,
    val mmap: Boolean = true,
    val temperature: Float = 0.7f,
    val outputCap: Int = 1024,
    val fixedBudget: Boolean = false,
    val lookupDecoding: Boolean = false,
    val lookupMaxN: Int = 8,
    val jsonMode: Boolean = false,
    val thinkingEnabled: Boolean = false,
    val systemPrompt: String = DEFAULT_SYSTEM,
    val thermalGuard: Boolean = true,
    val keepScreenOn: Boolean = true
) {
    companion object {
        const val DEFAULT_SYSTEM =
            "你是运行在小米澎湃 OS 设备上的本地助手。回答要直接、准确，先给结论再补充必要细节；" +
                    "不确定时明确说明，不要编造。"
    }
}

class SettingsStore(private val context: Context) {

    private object K {
        val modelPath = stringPreferencesKey("model_path")
        val nCtx = intPreferencesKey("n_ctx")
        val threads = intPreferencesKey("threads")
        val batchThreads = intPreferencesKey("batch_threads")
        val kvQ8 = booleanPreferencesKey("kv_q8")
        val flash = booleanPreferencesKey("flash")
        val mmap = booleanPreferencesKey("mmap")
        val temp = floatPreferencesKey("temp")
        val outCap = intPreferencesKey("out_cap")
        val fixed = booleanPreferencesKey("fixed_budget")
        val lookup = booleanPreferencesKey("lookup")
        val lookupN = intPreferencesKey("lookup_n")
        val thinking = booleanPreferencesKey("thinking_enabled")
        val json = booleanPreferencesKey("json_mode")
        val sys = stringPreferencesKey("system_prompt")
        val thermal = booleanPreferencesKey("thermal_guard")
        val keepOn = booleanPreferencesKey("keep_screen")
    }

    private fun decode(p: androidx.datastore.preferences.core.Preferences): Prefs =
        Prefs(
            modelPath = p[K.modelPath] ?: "",
            nCtx = p[K.nCtx] ?: 4096,
            threads = p[K.threads] ?: 6,
            batchThreads = p[K.batchThreads] ?: 8,
            kvQ8 = p[K.kvQ8] ?: true,
            flashAttn = p[K.flash] ?: true,
            mmap = p[K.mmap] ?: true,
            temperature = p[K.temp] ?: 0.7f,
            outputCap = p[K.outCap] ?: 1024,
            fixedBudget = p[K.fixed] ?: false,
            lookupDecoding = p[K.lookup] ?: false,
            lookupMaxN = p[K.lookupN] ?: 8,
            thinkingEnabled = p[K.thinking] ?: false,
            jsonMode = p[K.json] ?: false,
            systemPrompt = p[K.sys] ?: Prefs.DEFAULT_SYSTEM,
            thermalGuard = p[K.thermal] ?: true,
            keepScreenOn = p[K.keepOn] ?: true
        )

    val flow: Flow<Prefs> = context.ds.data.map(::decode)

    suspend fun initializeDeviceDefaults(ctx: Int, threads: Int, batch: Int) {
        context.ds.edit { p ->
            if (p[K.nCtx] == null) p[K.nCtx] = ctx
            if (p[K.threads] == null) p[K.threads] = threads
            if (p[K.batchThreads] == null) p[K.batchThreads] = batch
        }
    }

    suspend fun current(): Prefs = flow.first()

    suspend fun update(transform: (Prefs) -> Prefs) {
        context.ds.edit { p ->
            val next = transform(decode(p))
            p[K.modelPath] = next.modelPath
            p[K.nCtx] = next.nCtx
            p[K.threads] = next.threads
            p[K.batchThreads] = next.batchThreads
            p[K.kvQ8] = next.kvQ8
            p[K.flash] = next.flashAttn
            p[K.mmap] = next.mmap
            p[K.temp] = next.temperature
            p[K.outCap] = next.outputCap
            p[K.fixed] = next.fixedBudget
            p[K.lookup] = next.lookupDecoding
            p[K.lookupN] = next.lookupMaxN
            p[K.thinking] = next.thinkingEnabled
            p[K.json] = next.jsonMode
            p[K.sys] = next.systemPrompt
            p[K.thermal] = next.thermalGuard
            p[K.keepOn] = next.keepScreenOn
        }
    }
}
