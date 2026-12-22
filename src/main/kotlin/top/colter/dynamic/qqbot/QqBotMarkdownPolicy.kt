package top.colter.dynamic.qqbot

/** 仅记录明确的权限拒绝。每个插件实例管理自己的账号，不需要定时探测或落盘。 */
internal class QqBotMarkdownPolicy(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Capability { MARKDOWN, KEYBOARD }

    private val deniedUntil = mutableMapOf<Pair<String, Capability>, Long>()
    private val warningUntil = mutableMapOf<Pair<String, String>, Long>()

    @Synchronized
    fun allowed(account: String, capability: Capability): Boolean {
        val key = account to capability
        val until = deniedUntil[key] ?: return true
        if (now() < until) return false
        deniedUntil.remove(key)
        return true
    }

    /** 返回是否首次记录，以便并发拒绝时只告警一次。内容和参数错误不影响下一条。 */
    @Synchronized
    fun rejected(account: String, code: String): Boolean {
        val capability = when (code) {
            "304037" -> Capability.KEYBOARD
            "50056", "304036", "40034127" -> Capability.MARKDOWN
            else -> return warnOnce(account, code)
        }
        if (!allowed(account, capability)) return false
        deniedUntil[account to capability] = now() + 30 * 60_000L
        return true
    }

    @Synchronized
    fun warnOnce(account: String, reason: String): Boolean {
        val key = account to reason
        val time = now()
        if ((warningUntil[key] ?: Long.MIN_VALUE) > time) return false
        warningUntil.entries.removeIf { it.value <= time }
        warningUntil[key] = time + 60_000L
        return true
    }
}
