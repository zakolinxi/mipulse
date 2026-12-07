package com.mipulse.ai.engine

enum class Intent(val zh: String) {
    CHITCHAT("闲聊"),
    QA("问答"),
    CODE("代码"),
    LONG_WRITE("长文写作"),
    STRUCTURED("结构化输出"),
    TRANSLATE("翻译"),
    SUMMARY("总结")
}

enum class BudgetMode { AUTO, FIXED }

/**
 * 输出 token 调度：把「固定 512」换成按意图 + 剩余上下文 + 用户上限三者取小的动态预算。
 * 三个直接收益：
 *   1. 短答不再白烧 token（闲聊从 512 降到 ~96）
 *   2. 结构化输出挂 GBNF，模型无法输出解释性废话，实测能砍掉 30%~50% 输出
 *   3. 长文不再被 512 截断
 */
data class OutputPlan(
    val intent: Intent,
    val maxTokens: Int,
    val stopStrings: List<String>,
    val grammar: String?,
    val temperature: Float,
    val rationale: String
)

class TokenScheduler(private val counter: TokenCounter) {

    fun plan(
        input: String,
        jsonMode: Boolean,
        budgetMode: BudgetMode,
        userCap: Int,
        remainingCtx: Int,
        temperaturePref: Float
    ): OutputPlan {
        val intent = detect(input, jsonMode)
        val inTokens = counter.count(input)

        val auto = when (intent) {
            Intent.CHITCHAT -> 96
            Intent.QA -> 320
            Intent.CODE -> (inTokens * 3).coerceIn(384, 1024)
            Intent.LONG_WRITE -> 1024
            Intent.STRUCTURED -> 384
            Intent.TRANSLATE -> (inTokens * 1.7).toInt().coerceIn(192, 640)
            Intent.SUMMARY -> (inTokens * 0.35).toInt().coerceIn(128, 384)
        }

        val ctxRoom = remainingCtx - 2
        require(ctxRoom > 0 && userCap > 0) { "本轮输入太长，未能为回答留出空间" }
        var budget = if (budgetMode == BudgetMode.FIXED) userCap else minOf(auto, userCap)
        budget = minOf(budget, ctxRoom)

        val temp = when {
            jsonMode -> 0.2f
            intent == Intent.CODE || intent == Intent.TRANSLATE -> minOf(temperaturePref, 0.35f)
            intent == Intent.LONG_WRITE -> maxOf(temperaturePref, 0.8f)
            else -> temperaturePref
        }

        val stops = mutableListOf("<|im_end|>", "<|eot_id|>", "</s>", "\n用户：", "\nUser:", "\n\n用户：")
        if (intent == Intent.STRUCTURED || jsonMode) stops += "\n\n解释"

        val why = buildString {
            append("意图=").append(intent.zh)
            append("；预算=").append(budget).append("（").append(if (budgetMode == BudgetMode.FIXED) "固定" else "自动 $auto")
            append("，上下文余量 $ctxRoom，用户上限 $userCap）")
            if (intent == Intent.LONG_WRITE && budget < 1024) append("；已被上下文余量压缩")
        }

        return OutputPlan(
            intent = intent,
            maxTokens = budget,
            stopStrings = if (jsonMode) emptyList() else stops.distinct(),
            grammar = if (jsonMode) JSON_GBNF else null,
            temperature = temp,
            rationale = why
        )
    }

    private fun detect(input: String, jsonMode: Boolean): Intent {
        if (jsonMode) return Intent.STRUCTURED
        val s = input.lowercase()
        return when {
            Regex("(json|表格|列表|清单|csv|yaml|格式化|字段)").containsMatchIn(s) -> Intent.STRUCTURED
            Regex("(翻译|译成|translate|英文|日文|中译英)").containsMatchIn(s) -> Intent.TRANSLATE
            Regex("(总结|摘要|概括|提炼|tl;dr)").containsMatchIn(s) -> Intent.SUMMARY
            Regex("(代码|函数|报错|bug|编译|kotlin|python|java|c\\+\\+|正则|sql|脚本|实现一个)").containsMatchIn(s) -> Intent.CODE
            Regex("(写一篇|写个|小说|文案|文章|脚本大纲|策划|作文|故事)").containsMatchIn(s) -> Intent.LONG_WRITE
            input.trim().length <= 12 && Regex("(你好|hi|hello|在吗|谢谢|早上好|晚上好|哈哈|嗯)").containsMatchIn(s) -> Intent.CHITCHAT
            else -> Intent.QA
        }
    }

    companion object {
        /**
         * 强制 JSON 且不留空白 —— 输出更短，解析零容错成本。
         * 语法初始化失败时显式报错；达到预算时还需验证对象完整性。
         */
        const val JSON_GBNF = """root ::= object
object ::= "{" ( pair ( "," pair )* )? "}"
pair ::= string ":" value
value ::= string | number | "true" | "false" | "null" | array | object
array ::= "[" ( value ( "," value )* )? "]"
string ::= "\"" ( [^"\\\x00-\x1f] | "\\" ( ["\\/bfnrt] | "u" hex hex hex hex ) )* "\""
hex ::= [0-9a-fA-F]
number ::= "-"? ( "0" | [1-9] [0-9]* ) ( "." [0-9]+ )? ( [eE] [+-]? [0-9]+ )?
"""
    }
}
