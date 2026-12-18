package com.automation.work

/**
 * 联系人文字匹配（纯逻辑，可单测）。
 *
 * 归一化：全角转半角、转小写、只保留字母数字（去掉空格、下划线等分隔符），
 * 因此 John Smith 与 johnsmith、Alice_01 与 alice01 都能对上。
 * 排名：完全相等 > 前缀 > 包含；无匹配返回 null，绝不猜。
 * 调用方负责排除输入框自身的文字（输入框文字不算联系人证据）。
 */
object ContactMatcher {

    fun normalize(text: String): String {
        val sb = StringBuilder()
        for (ch in text) {
            val half = when {
                ch in '０'..'９' -> '0' + (ch - '０')
                ch in 'Ａ'..'Ｚ' -> 'A' + (ch - 'Ａ')
                ch in 'ａ'..'ｚ' -> 'a' + (ch - 'ａ')
                else -> ch
            }
            val lower = half.lowercaseChar()
            if (lower.isLetterOrDigit()) sb.append(lower)
        }
        return sb.toString()
    }

    /** 0=相等，1=前缀，2=包含，null=不匹配。 */
    fun rank(candidate: String, target: String): Int? {
        val c = normalize(candidate)
        val t = normalize(target)
        if (c.isBlank() || t.isBlank()) return null
        return when {
            c == t -> 0
            c.startsWith(t) -> 1
            c.contains(t) -> 2
            else -> null
        }
    }

    fun matches(candidate: String, target: String): Boolean = rank(candidate, target) != null

    /** v5.8.5 收件人门：聊天页核对必须完全相等，soso2 不能冒充 soso。 */
    fun exactMatches(candidate: String, target: String): Boolean =
        normalize(candidate).isNotBlank() && normalize(candidate) == normalize(target)

    /** 返回最佳匹配的原始候选文字；同排名取较短者；无匹配返回 null。 */
    fun bestMatch(candidates: List<String>, target: String): String? {
        var best: String? = null
        var bestRank = Int.MAX_VALUE
        for (candidate in candidates) {
            val r = rank(candidate, target) ?: continue
            if (r < bestRank || (r == bestRank && (best == null || candidate.length < best!!.length))) {
                best = candidate
                bestRank = r
            }
        }
        return best
    }
}
