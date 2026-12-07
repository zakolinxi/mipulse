package com.mipulse.ai.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.catch
import java.io.IOException
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

data class ModelSpec(
    val id: String,
    val name: String,
    val repo: String,
    val file: String,
    val approxMb: Int,
    val params: String,
    val note: String,
    val minRamMb: Int,
    /** 分片模型：llama.cpp 会自动在首分片所在目录寻找其余分片，因此只需保证同名同目录 */
    val otherShards: List<String> = emptyList()
) {
    val allFiles: List<String> get() = listOf(file) + otherShards
    fun urlOf(name: String): String = "https://www.modelscope.cn/models/$repo/resolve/master/$name"
    val url: String get() = urlOf(file)
}

data class LocalModel(val path: String, val name: String, val sizeMb: Long, val ready: Boolean)

object ModelCatalog {
    val all = listOf(
        ModelSpec(
            id = "qwen2.5-1.5b-q4",
            name = "Qwen2.5 1.5B · Q4_K_M",
            repo = "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
            file = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            approxMb = 1050,
            params = "1.5B",
            note = "最省电，首字响应最快，适合日常问答与摘要",
            minRamMb = 4096
        ),
        ModelSpec(
            id = "qwen2.5-3b-q4",
            name = "Qwen2.5 3B · Q4_K_M",
            repo = "Qwen/Qwen2.5-3B-Instruct-GGUF",
            file = "qwen2.5-3b-instruct-q4_k_m.gguf",
            approxMb = 1930,
            params = "3B",
            note = "综合推荐档：8 Elite 上 12GB 机型可开 8K 上下文",
            minRamMb = 8192
        ),
        ModelSpec(
            id = "qwen2.5-coder-3b-q4",
            name = "Qwen2.5 Coder 3B · Q4_K_M",
            repo = "Qwen/Qwen2.5-Coder-3B-Instruct-GGUF",
            file = "qwen2.5-coder-3b-instruct-q4_k_m.gguf",
            approxMb = 1930,
            params = "3B",
            note = "偏代码与结构化输出，配 JSON 模式效果最好",
            minRamMb = 8192
        ),
        ModelSpec(
            id = "qwen2.5-7b-q4",
            name = "Qwen2.5 7B · Q4_K_M",
            repo = "Qwen/Qwen2.5-7B-Instruct-GGUF",
            file = "qwen2.5-7b-instruct-q4_k_m-00001-of-00002.gguf",
            approxMb = 4470,
            params = "7B",
            note = "16GB 机型可用；建议 ctx 4096 以内以稳住速率",
            minRamMb = 12288,
            otherShards = listOf("qwen2.5-7b-instruct-q4_k_m-00002-of-00002.gguf")
        )
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }
}

sealed interface DownloadEvent {
    data class Progress(val receivedMb: Long, val totalMb: Long) : DownloadEvent
    data class Done(val path: String) : DownloadEvent
    data class Failed(val msg: String) : DownloadEvent
}

class ModelRepository(private val context: Context) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    val modelsDir: File = File(context.filesDir, "models").apply { mkdirs() }

    fun targetFile(spec: ModelSpec): File = File(modelsDir, spec.file)

    private fun gguf(f: File): Boolean = f.isFile && f.length() >= 24 && runCatching {
        java.io.DataInputStream(f.inputStream()).use { it.readInt()==0x47475546 }
    }.getOrDefault(false)
    private val shard = Regex("(.+)-(\\d{5})-of-(\\d{5})\\.gguf", RegexOption.IGNORE_CASE)
    fun listLocal(): List<LocalModel> = modelsDir.listFiles().orEmpty().filter { it.name.endsWith(".gguf",true) }
        .mapNotNull { f ->
            val m = shard.matchEntire(f.name)
            if (m != null && m.groupValues[2] != "00001") return@mapNotNull null
            val n = m?.groupValues?.get(3)?.toIntOrNull() ?: 1
            val group = if(m!=null && n in 1..1024) (1..n).map { i -> File(modelsDir,
                "${m.groupValues[1]}-${i.toString().padStart(5,'0')}-of-${m.groupValues[3]}.gguf") } else listOf(f)
            LocalModel(f.absolutePath,f.name,group.sumOf { it.length() }/1048576,n in 1..1024 && group.all(::gguf))
        }.sortedBy { it.name }

    /**
     * 断点续传下载。ModelScope 直链支持 Range，中途退出不会从头再来（手机流量友好）。
     */
    fun download(spec: ModelSpec): Flow<DownloadEvent> = flow {
        val files = spec.allFiles
        val approxTotal = spec.approxMb.toLong()
        var baseMb = 0L

        for ((index, name) in files.withIndex()) {
            val target = File(modelsDir, name)
            if (gguf(target)) {
                baseMb += target.length() / (1024 * 1024)
                if (index == files.size - 1) emit(DownloadEvent.Done(targetFile(spec).absolutePath))
                continue
            }
            val part = File(target.absolutePath + ".part")
            var existing = if (part.exists()) part.length() else 0L

            val req = Request.Builder().url(spec.urlOf(name)).apply {
                if (existing > 0) header("Range", "bytes=$existing-")
            }.build()

            var failed = false
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 416) part.delete() // range no longer valid; restart on retry
                    emit(DownloadEvent.Failed("HTTP ${resp.code}｜$name 拉取失败"))
                    failed = true
                    return@use
                }
                val body = resp.body
                if (body == null) {
                    emit(DownloadEvent.Failed("响应为空"))
                    failed = true
                    return@use
                }
                val total = if (resp.code == 206) {
                    val range=Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(resp.header("Content-Range").orEmpty())
                    if(range==null || range.groupValues[1].toLongOrNull()!=existing) throw IOException("续传偏移不符")
                    range.groupValues[3].toLong()
                } else body.contentLength()
                if (resp.code != 206 && existing > 0) {
                    part.delete()
                    existing = 0
                }

                RandomAccessFile(part, "rw").use { out ->
                    if (existing == 0L) out.setLength(0)
                    out.seek(existing)
                    body.byteStream().use { input ->
                        val buf = ByteArray(256 * 1024)
                        var lastMb = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            existing += n
                            val nowMb = baseMb + existing / (1024 * 1024)
                            val totalMb = maxOf(approxTotal, baseMb + if (total > 0) total / (1024 * 1024) else 0L)
                            if (nowMb - lastMb >= 8) {
                                lastMb = nowMb
                                emit(DownloadEvent.Progress(nowMb, totalMb))
                            }
                        }
                    }
                }
                if (total >= 0 && part.length() != total) throw IOException("模型尚未下载完整，请重试续传")
            }
            if (failed) return@flow

            if (!gguf(part)) { part.delete(); throw IOException("下载内容不是 GGUF") }
            if (!part.renameTo(target)) {
                emit(DownloadEvent.Failed("重命名失败：$name"))
                return@flow
            }
            baseMb += target.length() / (1024 * 1024)
            emit(DownloadEvent.Progress(baseMb, maxOf(approxTotal, baseMb)))
            if (index == files.size - 1) emit(DownloadEvent.Done(targetFile(spec).absolutePath))
        }
    }.catch { e ->
        if (e !is IOException && e !is SecurityException) throw e
        emit(DownloadEvent.Failed(e.message ?: "下载失败，请重试"))
    }.flowOn(Dispatchers.IO)

    fun delete(path: String): Boolean = File(path).delete()
}
