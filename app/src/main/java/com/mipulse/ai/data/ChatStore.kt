package com.mipulse.ai.data

import android.content.Context
import com.mipulse.ai.engine.AnswerStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
data class StoredMsg(val role: String, val content: String, val ts: Long = 0L)

@Serializable
data class Session(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "新对话",
    val msgs: List<StoredMsg> = emptyList(),
    val updated: Long = System.currentTimeMillis()
) {
    fun preview(): String = msgs.lastOrNull { it.role == "user" }?.content?.take(24) ?: "空对话"
}

@Serializable
private data class SessionsFile(val sessions: List<Session> = emptyList())

class ChatStore(private val context: Context) {
    class RecoveredHistory(message: String, cause: Throwable): java.io.IOException(message,cause)

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val file: File get() = File(context.filesDir, "sessions.json")

    private val disk get() = android.util.AtomicFile(file)
    suspend fun load(): List<Session> = withContext(Dispatchers.IO) {
        val raw = try { disk.openRead().bufferedReader().use { it.readText() } }
        catch (e: java.io.FileNotFoundException) { if (!file.exists()) return@withContext emptyList() else throw e }
        try {
            json.decodeFromString<SessionsFile>(raw).sessions.map { session ->
                session.copy(msgs = session.msgs.mapNotNull { msg ->
                    if (msg.role != "assistant") msg else AnswerStream.cleanLegacy(msg.content)
                        .takeUnless { it.isBlank() }?.let { msg.copy(content = it) }
                })
            }
        }
        catch (e: kotlinx.serialization.SerializationException) {
            val backup=File(file.parentFile,"sessions-damaged-${System.currentTimeMillis()}.json")
            java.nio.file.Files.move(file.toPath(),backup.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            throw RecoveredHistory("会话文件损坏，原件已另存为 ${backup.name}",e)
        }
    }

    suspend fun save(sessions: List<Session>) = withContext(Dispatchers.IO) {
        val payload=json.encodeToString(SessionsFile.serializer(),SessionsFile(sessions)).toByteArray()
        val atomic=disk; val stream=atomic.startWrite()
        try { stream.write(payload); atomic.finishWrite(stream) }
        catch(e: Throwable) { atomic.failWrite(stream); throw e }
    }
}
