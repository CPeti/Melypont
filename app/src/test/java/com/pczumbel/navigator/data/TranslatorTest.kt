package com.pczumbel.navigator.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorTest {

    @Test fun parsesGoogleTranslateSentences() {
        val raw = """[[["From the lake you go up. ","Dal lago si sale. ",null,null,3],["Then into the cave.","Poi nella grotta.",null,null,3]],null,"it"]"""
        assertEquals("From the lake you go up. Then into the cave.", Translator.parseGoogleResponse(raw))
    }

    @Test fun invalidResponsesReturnNull() {
        listOf("", "<html>error</html>", "[]", "[[]]", "[[\"not an array\"]]").forEach {
            assertNull(it, Translator.parseGoogleResponse(it))
        }
    }

    @Test fun chunksLongDescriptionsOnParagraphAndWordBoundaries() {
        val text = "First paragraph.\n\nSecond paragraph.\n\n" + "word ".repeat(30).trim()
        val chunks = Translator.chunkText(text, maxChars = 40)
        assertEquals("First paragraph.\n\nSecond paragraph.", chunks.first())
        assertTrue(chunks.size > 2)
        assertTrue(chunks.all { it.length <= 40 })
    }
}
