package com.localskydive.agent

import com.localskydive.agent.config.AgentPreferences
import com.localskydive.agent.engine.ThinkingPolicy
import com.localskydive.agent.localtools.ShareIntentCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareIntentCommandTest {

    @Test
    fun share_validatesActionAndMimeType() {
        assertTrue(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", "text/plain"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND_MULTIPLE", "text/plain"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", "image/png"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", "text/html"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.VIEW", "text/plain"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.PROCESS_TEXT", "text/plain"))
        assertFalse(ShareIntentCommand.isValidShareRequest(null, "text/plain"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", null))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", "text/plain; charset=utf-8"))
        assertFalse(ShareIntentCommand.isValidShareRequest("android.intent.action.SEND", ""))
    }

    @Test
    fun share_plainTextTrimmedAndReady() {
        val shared = ShareIntentCommand.build("  Open Settings and turn on Wi-Fi  ", null)!!
        assertEquals("Open Settings and turn on Wi-Fi", shared.text)
        assertFalse(shared.truncated)
        assertFalse(shared.linkOnly)
        assertFalse(shared.subjectIncluded)
    }

    @Test
    fun share_whitespaceOnlyOrNullIsEmpty() {
        assertNull(ShareIntentCommand.build(null, null))
        assertNull(ShareIntentCommand.build("", null))
        assertNull(ShareIntentCommand.build("   \n\t\r  ", null))
        assertNull(ShareIntentCommand.build("   \n\t  ", "  \t "))
        assertEquals("", ShareIntentCommand.normalize(null))
        assertEquals("", ShareIntentCommand.normalize("   "))
    }

    @Test
    fun share_collapsesNewlinesTabsAndWhitespace() {
        val shared = ShareIntentCommand.build("line1\n\nline2\t  line3    line4", null)!!
        assertEquals("line1 line2 line3 line4", shared.text)
    }

    @Test
    fun share_stripsControlAndHiddenBidiCharacters() {
        val shared = ShareIntentCommand.build("go\u0007 to\u202E settings\u200F now", null)!!
        assertEquals("go to settings now", shared.text)
        assertEquals("abc def", ShareIntentCommand.normalize("abc\u0000\n\r\tdef"))
        assertNull(ShareIntentCommand.build("\u200B\u200F\u202E \u0007", null))
        assertEquals("hello world", ShareIntentCommand.normalize("\uFEFFhello\u2066 world\u2069"))
    }

    @Test
    fun share_truncatesAt8000WithoutSplittingSurrogatePair() {
        assertEquals(8000, ShareIntentCommand.MAX_COMMAND_LENGTH)

        val exact = "a".repeat(ShareIntentCommand.MAX_COMMAND_LENGTH)
        val ok = ShareIntentCommand.build(exact, null)!!
        assertEquals(8000, ok.text.length)
        assertFalse(ok.truncated)

        val long = "a".repeat(ShareIntentCommand.MAX_COMMAND_LENGTH + 50)
        val cut = ShareIntentCommand.build(long, null)!!
        assertEquals(8000, cut.text.length)
        assertTrue(cut.truncated)

        val emoji = "a".repeat(7999) + "😀" + "b".repeat(100)
        val safe = ShareIntentCommand.build(emoji, null)!!
        assertEquals(7999, safe.text.length)
        assertTrue(safe.truncated)
        assertFalse(safe.text.contains("\uD83D"))
    }

    @Test
    fun share_linkOnlyDetection() {
        val link = ShareIntentCommand.build("  https://example.com/path?x=1&y=2  ", null)!!
        assertTrue(link.linkOnly)
        assertEquals("https://example.com/path?x=1&y=2", link.text)

        assertTrue(ShareIntentCommand.build("www.example.com", null)!!.linkOnly)
        assertTrue(ShareIntentCommand.build("HTTP://EXAMPLE.COM/A", null)!!.linkOnly)
        assertFalse(ShareIntentCommand.build("open https://example.com", null)!!.linkOnly)
        assertFalse(ShareIntentCommand.build("https://one.example https://two.example", null)!!.linkOnly)
        assertFalse(ShareIntentCommand.build("example.com", null)!!.linkOnly)
        assertFalse(ShareIntentCommand.isLinkOnly("https://"))
        assertFalse(ShareIntentCommand.isLinkOnly(""))
    }

    @Test
    fun share_subjectAndTextCombined() {
        val shared = ShareIntentCommand.build("https://example.com/article", "Article Title")!!
        assertEquals("Article Title https://example.com/article", shared.text)
        assertTrue(shared.subjectIncluded)
        assertFalse(shared.linkOnly)

        val onlySubject = ShareIntentCommand.build("   ", "Subject Only")!!
        assertEquals("Subject Only", onlySubject.text)
        assertTrue(onlySubject.subjectIncluded)

        val same = ShareIntentCommand.build("Duplicate text", "Duplicate text")!!
        assertEquals("Duplicate text", same.text)
        assertTrue(same.subjectIncluded)

        val noSubject = ShareIntentCommand.build("Plain text", "   ")!!
        assertEquals("Plain text", noSubject.text)
        assertFalse(noSubject.subjectIncluded)
    }

    @Test
    fun vercelGateway_usesDedicatedKeyBucketAndOpenAiCompatThinking() {
        assertEquals("vercel", AgentPreferences.providerBucketFor(AgentPreferences.DEFAULT_VERCEL_URL))
        assertEquals("vercel", AgentPreferences.providerBucketFor("https://ai-gateway.vercel.sh/v1"))
        val thinking = ThinkingPolicy.plan(
            baseUrl = AgentPreferences.DEFAULT_VERCEL_URL,
            modelName = AgentPreferences.DEFAULT_VERCEL_MODEL,
            isExternal = true,
            levelId = "auto"
        )
        assertEquals(ThinkingPolicy.Provider.OPENAI_COMPAT, thinking.provider)
        assertFalse(thinking.useReasoningObject)
    }
}
