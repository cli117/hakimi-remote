package com.hakimi.remote

object AssistUtils {

    /**
     * Converts a Markdown assistant reply into clean, natural spoken text for Android TTS.
     * Strips fenced code blocks, inline code ticks, links, headings, and bullet noise, and caps
     * length so TTS speaks concisely without droning through giant code dumps.
     */
    fun cleanReplyForSpeech(raw: String, maxChars: Int = 360): String {
        if (raw.isBlank()) return ""
        var text = raw
            .replace(Regex("```[\\s\\S]*?```"), "，代码片段已显示在屏幕上，")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\s*[-*•+]\\s+"), "")
            .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
            .replace(Regex("\\*([^*]+)\\*"), "$1")
            .replace(Regex("__([^_]+)__"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.length > maxChars) {
            text = text.take(maxChars).trimEnd() + "……完整内容请查看屏幕。"
        }
        return text
    }

    /**
     * Checks whether the system Settings.Secure "assistant" component string points to this app.
     */
    fun isAppDefaultAssistant(assistantSetting: String?, packageName: String): Boolean {
        val raw = assistantSetting?.trim().orEmpty()
        if (raw.isEmpty() || packageName.isBlank()) return false
        return raw == packageName || raw.startsWith("$packageName/")
    }
}
