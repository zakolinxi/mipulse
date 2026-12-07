package com.mipulse.ai.data

import android.content.Context
import kotlinx.coroutines.*
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 本地导入：把手机存储里的 GGUF 复制进应用私有目录。
 *
 * 为什么要复制而不是直接引用 content:// ：llama.cpp 要拿到真实文件路径才能 mmap，
 * SAF 的 Uri 无法直接映射成 fd 路径。复制是一次性成本，换取后续秒级加载与可分片拼装。
 */
class ModelImporter(private val context: Context, private val modelsDir: File) {

    data class Entry(val uri: Uri, val name: String, val size: Long)

    fun displayName(uri: Uri): String? = query(uri, OpenableColumns.DISPLAY_NAME)

    fun sizeOf(uri: Uri): Long = query(uri, OpenableColumns.SIZE)?.toLongOrNull() ?: -1L

    private fun query(uri: Uri, col: String): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(col), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(col)
                if (idx >= 0) c.getString(idx) else null
            } else null
        }
    }.getOrNull()

    /** 目录导入：只取一层内的 .gguf（分片模型的分片通常都在同一目录）。 */
    fun listFromTree(treeUri: Uri): List<Entry> = runCatching {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@runCatching emptyList()
        root.listFiles()
            .filter { it.isFile && it.name?.lowercase()?.endsWith(".gguf") == true }
            .mapNotNull { f ->
                val n = f.name ?: return@mapNotNull null
                Entry(f.uri, n, f.length())
            }
    }.getOrDefault(emptyList())

    fun describe(uris: List<Uri>): List<Entry> = uris.mapNotNull { u ->
        val n = displayName(u) ?: return@mapNotNull null
        Entry(u, n, sizeOf(u))
    }

    /**
     * 复制单个文件，返回本地绝对路径。
     * @param onProgress (已复制字节, 总字节；总字节未知时为 -1)
     */
    suspend fun copy(entry: Entry, onProgress: (Long, Long) -> Unit): Result<String> = withContext(Dispatchers.IO) { try { Result.success(copyFile(entry, onProgress)) } catch (e: IOException) { Result.failure(e) } catch(e: SecurityException) { Result.failure(e) } }

    private suspend fun copyFile(entry: Entry, onProgress: (Long,Long) -> Unit): String {
        val name = entry.name.ifBlank { "imported-${System.currentTimeMillis()}.gguf" }
        if (name != File(name).name || !name.endsWith(".gguf",true) || name.contains('\\')) throw IOException("无效的 GGUF 文件名")
        val target = File(modelsDir, name)

        // 同名同大小 → 视为已导入，跳过
        if (target.exists() && entry.size >= 24 && target.length() == entry.size && target.inputStream().use { java.io.DataInputStream(it).readInt() == 0x47475546 }) {
            onProgress(entry.size, entry.size)
            return target.absolutePath
        }

        val need = if (entry.size > 0) entry.size else 0L
        val headroom = 64L * 1024 * 1024
        if (modelsDir.usableSpace < need + headroom) {
            throw IOException("存储空间不足，需要约 ${(need + headroom) / (1024 * 1024)} MB")
        }

        val part = File(target.absolutePath + ".import.part")
        if (part.exists()) part.delete()

        val input = context.contentResolver.openInputStream(entry.uri)
            ?: throw IOException("无法读取所选文件（权限已失效，请重新选择）")

        input.use { ins ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(1024 * 1024)
                var copied = 0L
                var lastTick = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                    if (copied - lastTick >= 8L * 1024 * 1024) {
                        lastTick = copied
                        onProgress(copied, entry.size)
                    }
                }
                out.fd.sync()
            }
        }

        val magic = runCatching {
            part.inputStream().use { s -> val b = ByteArray(4); s.read(b); String(b, Charsets.US_ASCII) }
        }.getOrDefault("")
        if (magic != "GGUF" || part.length() < 24 || (entry.size > 0 && part.length() != entry.size)) {
            part.delete()
            throw IOException("不是有效的 GGUF 文件：$name（请确认不是 .safetensors 或半截下载）")
        }

        java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

        onProgress(target.length(), target.length())
        return target.absolutePath
    }
}
