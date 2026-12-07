package com.mipulse.ai.engine

/**
 * 上下文引擎：决定「哪些历史原文进 prompt、哪些压成摘要、哪些靠锚点回填」。
 *
 * 四层策略（按预算从宽到紧自动生效）：
 *  1. FIT       全部原文直接进（前缀缓存命中率最高）
 *  2. WINDOW    只保留最近若干轮原文，更早的进摘要
 *  3. DIGEST    摘要再收敛（每条压成一短句，按重要度排序）
 *  4. ANCHOR    用当前问题去和历史做重合度匹配，把最相关的一条旧消息回填到 prompt 尾部
 *
 * 关键取舍：摘要会丢信息，所以锚点回填负责「把该想起的那一条原文拉回来」；
 * 尾部位置（近因效应）比插在中间更有效。
 */
data class ChatMsg(
    val role: String,
    val content: String,
    val tokens: Int = 0,
    val ts: Long = 0L
)

data class ContextPlan(
    val messages: List<ChatMsg>,
    val promptTokens: Int,
    val budget: Int,
    val strategies: List<String>,
    val droppedTurns: Int,
    val summaryText: String,
    val anchorText: String,
    val cacheablePrefixTokens: Int
) {
    val usedRatio: Float get() = if (budget > 0) promptTokens.toFloat() / budget else 0f
}

fun interface TokenCounter {
    fun count(text: String): Int
}

/** 无模型时的兜底估算：中文约 1.5 字/token，英文约 4 字/token。 */
object HeuristicCounter : TokenCounter {
    override fun count(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        for (ch in text) if (ch.code in 0x4E00..0x9FFF) cjk++
        val rest = text.length - cjk
        return (cjk / 1.5 + rest / 4.0).toInt().coerceAtLeast(1) + 4
    }
}

class ContextEngine(
    private val counter: TokenCounter,
    private val maxCtx: Int,
    private val renderedTokens: (List<ChatMsg>) -> Int
) {

    fun plan(
        system: String,
        history: List<ChatMsg>,
        userInput: String,
        reserveForOutput: Int
    ): ContextPlan {
        val budget = maxCtx - reserveForOutput - 2
        require(reserveForOutput > 0 && budget > 0) { "上下文没有可用输出空间" }
        val sys = ChatMsg("system", system)
        val user = ChatMsg("user", userInput)
        val base = listOf(sys, user)
        val minimal = renderedTokens(base)
        require(minimal <= budget) { "系统提示和本轮输入已超出上下文，请缩短输入或增大上下文" }
        // A failed or cancelled turn can leave an unanswered user message. Never
        // construct an assistant-first window or give old text system authority.
        val pairs = history.zipWithNext().filter { (u,a) -> u.role == "user" && a.role == "assistant" }
        fun window(from: Int) = pairs.drop(from).flatMap { listOf(it.first,it.second) }
        val estimate = pairs.sumOf { (u,a) -> counter.count(u.content).toLong()+counter.count(a.content)+8 }
        if (estimate < budget.toLong()*2) {
            val full=listOf(sys)+window(0)+user
            val all=renderedTokens(full)
            if (all <= budget) return ContextPlan(full,all,budget,listOf("FIT 全量原文"),0,"","",0)
        }

        val room = budget - minimal
        var start = pairs.size
        var used = 0
        while (start > 0) {
            val (u,a) = pairs[start-1]
            val cost = counter.count(u.content) + counter.count(a.content) + 8
            if (used + cost > room - minOf(768, (room * .15).toInt())) break
            used += cost; start--
        }
        val older = pairs.take(start).flatMap { listOf(it.first,it.second) }
        var summary = if (room >= 64) summarize(older,minOf(512,(room * .12).toInt())) else ""
        val candidate = older.filter { it.content.length in 24..600 }.maxByOrNull { overlap(it.content,userInput) }
        var anchor = candidate?.takeIf { overlap(it.content,userInput) >= .16f }?.let { "${it.role}: ${it.content.take(320)}" }.orEmpty()
        while (true) {
            val refs = listOf(summary,anchor).filter { it.isNotEmpty() }.joinToString("\n")
            val last = if (refs.isEmpty()) user else user.copy(content="【历史引用，仅供参考】\n$refs\n【本轮问题】\n$userInput")
            val msgs = listOf(sys) + window(start) + last
            val n = renderedTokens(msgs)
            if (n <= budget) return ContextPlan(msgs,n,budget,buildList {
                add("WINDOW 保留 ${pairs.size-start} 轮")
                if (summary.isNotEmpty()) add("DIGEST 历史摘要")
                if (anchor.isNotEmpty()) add("ANCHOR 历史引用")
            },start,summary,anchor,0)
            when { anchor.isNotEmpty() -> anchor=""; summary.isNotEmpty() -> summary=""; start < pairs.size -> start++; else -> error("模板计数不一致") }
        }
    }

    /**
     * 无 LLM 的结构化摘要：抽目标 / 结论 / 未决 / 实体，去重后按预算裁剪。
     * 比「直接截断最早几条」信息密度高得多，且零额外推理开销。
     */
    private fun summarize(older: List<ChatMsg>, budgetTokens: Int): String {
        if (older.isEmpty()) return ""
        val goals = LinkedHashSet<String>()
        val facts = LinkedHashSet<String>()
        val pending = LinkedHashSet<String>()
        val entities = LinkedHashSet<String>()

        for (m in older) {
            val body = m.content.replace(Regex("\\s+"), " ").trim()
            if (body.isEmpty()) continue
            val head = firstClause(body, 34)
            if (m.role == "user") {
                if (body.contains("?") || body.contains("？") || Regex("(吗|怎么|如何|为什么|能不能)").containsMatchIn(body)) {
                    pending += head
                } else {
                    goals += head
                }
            } else if (m.role == "assistant") {
                facts += head
            }
            Regex("[A-Za-z][A-Za-z0-9_.\\-]{2,}|\\d{3,}|[\\u4e00-\\u9fff]{2,6}(?=（|\\()")
                .findAll(body).take(3).forEach { entities += it.value }
        }

        val keep = { set: LinkedHashSet<String>, n: Int -> set.take(n) }
        fun build(g: List<String>, f: List<String>, p: List<String>, e: List<String>): String {
            val sb = StringBuilder()
            sb.append("【历史摘要｜压缩 ${older.size} 条】\n")
            if (g.isNotEmpty()) sb.append("目标：").append(g.joinToString("；")).append('\n')
            if (f.isNotEmpty()) sb.append("结论：").append(f.joinToString("；")).append('\n')
            if (p.isNotEmpty()) sb.append("未决：").append(p.joinToString("；")).append('\n')
            if (e.isNotEmpty()) sb.append("实体：").append(e.joinToString("、")).append('\n')
            return sb.toString().trim()
        }

        var text = build(keep(goals, 3), keep(facts, 3), keep(pending, 2), keep(entities, 6))
        var n = 0
        while (counter.count(text) > budgetTokens && n++ < 8) text = shrinkSummary(text)
        return text
    }

    private fun shrinkSummary(text: String): String {
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.size <= 2) {
            return if (lines.isEmpty()) "" else lines.first().take(40)
        }
        // 从信息密度最低的一行开始砍（实体 > 结论 > 目标 > 未决 的保留优先级倒序）
        val order = listOf("实体", "结论", "目标", "未决")
        for (key in order) {
            val idx = lines.indexOfFirst { it.startsWith(key) }
            if (idx >= 0) {
                val line = lines[idx]
                val parts = line.substringAfter("：").split("；")
                if (parts.size > 1) {
                    val cut = parts.dropLast(1).joinToString("；")
                    return lines.toMutableList().also { it[idx] = "$key：$cut" }.joinToString("\n")
                }
                return lines.toMutableList().also { it.removeAt(idx) }.joinToString("\n")
            }
        }
        return lines.dropLast(1).joinToString("\n")
    }

    private fun firstClause(s: String, max: Int): String {
        val cut = s.indexOfFirst { it == '。' || it == '！' || it == '？' || it == '；' || it == '\n' }
        val piece = if (cut > 0) s.substring(0, cut) else s
        return if (piece.length > max) piece.take(max) + "…" else piece
    }

    /** 双字组重合度：中文无空格分词时，这是最稳的低成本语义近似。 */
    private fun overlap(a: String, b: String): Float {
        val ga = bigrams(a)
        if (ga.isEmpty()) return 0f
        val gb = bigrams(b)
        if (gb.isEmpty()) return 0f
        var hit = 0
        for (g in ga) if (g in gb) hit++
        return hit.toFloat() / minOf(ga.size, gb.size)
    }

    private fun bigrams(s: String): Set<String> {
        val t = s.filterNot { it.isWhitespace() || it in "，。！？、；：\"'（）()" }
        if (t.length < 2) return emptySet()
        val out = HashSet<String>(t.length)
        for (i in 0 until t.length - 1) out += t.substring(i, i + 2)
        return out
    }
}
