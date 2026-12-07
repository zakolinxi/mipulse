package com.mipulse.ai.engine

/** The first displayable fragment is synchronous; fast bursts publish at most once per frame interval. */
internal class LiveAnswer(private val clock: () -> Long = System::nanoTime,
                          private val publish: (String) -> Unit) {
    private val text = StringBuilder()
    private var sent = 0
    private var last = 0L
    val length get() = text.length
    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        text.append(chunk)
        val now = clock()
        if (sent == 0 || now-last >= 32_000_000L) { publish(text.toString()); sent=text.length; last=now }
    }
    fun finish(): String = text.toString().also { if (sent != text.length) publish(it) }
}
