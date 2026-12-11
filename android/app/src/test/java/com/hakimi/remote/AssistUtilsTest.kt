package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistUtilsTest {

    @Test
    fun cleanReplyForSpeechStripsMarkdownAndCodeBlocks() {
        val md = """
            ### 总结
            - 已经把 **屏幕亮度** 调到 `30%`
            - 详情见 [文档](https://example.com/a)
            ```bash
            echo secret
            ```
        """.trimIndent()
        val spoken = AssistUtils.cleanReplyForSpeech(md)
        assertFalse(spoken.contains("```"))
        assertFalse(spoken.contains("https://"))
        assertFalse(spoken.contains("**"))
        assertTrue(spoken.contains("总结"))
        assertTrue(spoken.contains("屏幕亮度"))
        assertTrue(spoken.contains("代码片段已显示在屏幕上"))
    }

    @Test
    fun cleanReplyForSpeechCapsLongReplies() {
        val longText = "这是一段很长的测试回复。".repeat(80)
        val spoken = AssistUtils.cleanReplyForSpeech(longText, maxChars = 100)
        assertTrue(spoken.endsWith("……完整内容请查看屏幕。"))
        assertTrue(spoken.length <= 120)
    }

    @Test
    fun isAppDefaultAssistantMatchesComponentOrPackage() {
        assertTrue(
            AssistUtils.isAppDefaultAssistant(
                "com.hakimi.remote/com.hakimi.remote.HakimiVoiceInteractionService",
                "com.hakimi.remote"
            )
        )
        assertTrue(AssistUtils.isAppDefaultAssistant("com.hakimi.remote", "com.hakimi.remote"))
        assertFalse(
            AssistUtils.isAppDefaultAssistant(
                "com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService",
                "com.hakimi.remote"
            )
        )
        assertFalse(AssistUtils.isAppDefaultAssistant(null, "com.hakimi.remote"))
        assertEquals("", AssistUtils.cleanReplyForSpeech("   "))
    }
}
