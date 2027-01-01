package dev.efah.nextbox.ai

/** Alpha3 P0 模型切换：自然语言意图 + 真实档案候选解析（纯 Kotlin 可单测）。
 * 只解析/匹配，不改配置；改配置走 RepairExecutor 事务 + 用户确认 + 真实复测。
 * 没有对应服务商档案（无 Key）时绝不编造，明确提示先添加。 */

data class ModelCandidate(val profileId: Long, val profileName: String,
                          val provider: String, val model: String, val baseUrl: String)

sealed interface ModelMatch {
    data object None : ModelMatch
    data class Single(val candidate: ModelCandidate) : ModelMatch
    data class Multiple(val candidates: List<ModelCandidate>) : ModelMatch
    /** 识别出服务商但本机没有该服务商档案/Key，无法切换。 */
    data class NoProfile(val provider: String) : ModelMatch
}

object ModelSwitch {
    // 服务商目录：别名 -> (显示名, host 关键词, 已知模型)。模型名仅作候选，
    // 真实可用性以切换后真实请求复测为准，失败回滚。
    private data class Provider(val name: String, val aliases: List<String>,
                                val hostKeys: List<String>, val models: List<String>)
    private val providers = listOf(
        Provider("DeepSeek", listOf("deepseek", "深度求索"), listOf("deepseek"),
            listOf("deepseek-chat", "deepseek-reasoner")),
        Provider("OpenAI", listOf("openai", "gpt", "chatgpt"), listOf("openai"),
            listOf("gpt-4o-mini", "gpt-4o")),
        Provider("Gemini", listOf("gemini", "谷歌", "google"), listOf("generativelanguage", "googleapis"),
            listOf("gemini-3.5-flash-lite", "gemini-2.5-flash")),
        Provider("Claude", listOf("claude", "anthropic"), listOf("anthropic"),
            listOf("claude-sonnet-4-5", "claude-haiku-4-5")),
        Provider("通义千问", listOf("通义", "千问", "qwen", "dashscope"), listOf("dashscope", "aliyuncs"),
            listOf("qwen-plus", "qwen-turbo")),
        Provider("Kimi", listOf("kimi", "moonshot"), listOf("moonshot"),
            listOf("moonshot-v1-8k", "kimi-k2-0711-preview")),
    )

    /** 聊天指令解析：返回目标查询词（服务商/模型名），非切换指令返回 null。
     * 必须在节点 connectQuery 之前判断：「换成 DeepSeek」是换模型不是换节点。 */
    fun switchQuery(text: String): String? {
        val t = text.trim()
        if (Regex("为什么|怎么|如何|哪个.*好|推荐").containsMatchIn(t)) return null
        val m = Regex("^(?:请|帮我)?\\s*(?:切换到|切到|换到|换成|换为|改用|使用|用)\\s*(.+?)(?:模型)?[。！!？?]?$")
            .find(t) ?: Regex("^(?:把)?(?:模型|ai|AI)\\s*(?:切换到|切到|换到|换成|换为|改成|改用)\\s*(.+?)(?:模型)?[。！!？?]?$")
            .find(t) ?: return null
        val q = m.groupValues[1].trim().removeSuffix("模型").trim()
        if (q.isEmpty() || q.length > 40) return null
        // 只有命中服务商/模型关键词才算模型指令，否则交回节点指令（如「连接日本」不进这里）
        val low = q.lowercase()
        val hit = providers.any { p -> p.aliases.any { low.contains(it) } ||
            p.models.any { low.contains(it) || it.contains(low) } } ||
            Regex("模型$").containsMatchIn(t.trim().trimEnd('。', '！', '!', '？', '?'))
        return if (hit) q else null
    }

    private fun providerOf(profile: AiProfile): Provider? {
        val name = profile.name.lowercase(); val host = profile.baseUrl.lowercase()
        val model = profile.model.lowercase()
        return providers.firstOrNull { p -> p.hostKeys.any { host.contains(it) } ||
            p.aliases.any { name.contains(it) } || p.models.any { model.startsWith(it.substringBefore('-')) && model.contains(it.substringBefore('-')) } }
    }

    /** 在真实档案中解析候选：同服务商档案 ×（档案当前模型 + 目录模型）。
     * 查询含具体模型名时只保留该模型；只说服务商且多模型/多档案 -> Multiple 让用户选。 */
    fun resolve(query: String, profiles: List<AiProfile>): ModelMatch {
        val low = query.trim().lowercase()
        val provider = providers.firstOrNull { p -> p.aliases.any { low.contains(it) } ||
            p.models.any { low.contains(it) } }
        // 直接按档案名/模型名匹配（自定义服务商）
        val direct = profiles.filter { it.name.lowercase().contains(low) ||
            it.model.lowercase() == low }
        if (provider == null) {
            val c = direct.map { ModelCandidate(it.id, it.name, it.name, it.model, it.baseUrl) }
                .distinctBy { it.profileId to it.model }
            return when (c.size) { 0 -> ModelMatch.None; 1 -> ModelMatch.Single(c[0])
                else -> ModelMatch.Multiple(c) }
        }
        val matched = profiles.filter { providerOf(it) == provider }
        if (matched.isEmpty()) return ModelMatch.NoProfile(provider.name)
        val wantedModel = provider.models.firstOrNull { low.contains(it) }
            ?: matched.map { it.model }.firstOrNull { low.contains(it.lowercase()) }
        val candidates = matched.flatMap { p ->
            val models = if (wantedModel != null) listOf(wantedModel)
                else (listOf(p.model) + provider.models).distinct()
            models.map { ModelCandidate(p.id, p.name, provider.name, it, p.baseUrl) }
        }.distinctBy { it.profileId to it.model }
        return when (candidates.size) { 0 -> ModelMatch.NoProfile(provider.name)
            1 -> ModelMatch.Single(candidates[0]); else -> ModelMatch.Multiple(candidates) }
    }
}
