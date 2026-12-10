package com.yiqiu.shirohaquiz.ui.text

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LatexDisplayFormatterBoldTest {
    private val c = Color(0xFF6200EE)

    @Test
    fun boldKeyword() {
        val a = LatexDisplayFormatter.formatAnnotated("**关键词** 普通文本")
        val s = a.annotations.firstOrNull { it.start == 0 && it.end == 3 }?.span as? SpanStyle
        assertTrue(s != null && s.color == c && s.fontWeight == FontWeight.Bold)
        assertEquals("关键词", a.text.subSequence(0, 3).toString())
    }

    @Test
    fun bracketNoSpan() {
        val a = LatexDisplayFormatter.formatAnnotated("见〔药理·第X章 第Y节〕")
        assertTrue(a.annotations.isEmpty())
        assertEquals("见〔药理·第X章 第Y节〕", a.text)
    }

    @Test
    fun formulaNoSpanButBoldAfter() {
        val a = LatexDisplayFormatter.formatAnnotated("$E=mc^2$ 与 **速率**")
        assertEquals(1, a.annotations.size)
        val s = a.annotations[0]
        assertEquals("速率", a.text.subSequence(s.start, s.end).toString())
        assertTrue(s.span is SpanStyle && s.span.color == c && s.span.fontWeight == FontWeight.Bold)
    }

    @Test
    fun plainUnchanged() {
        val src = "纯文本，无任何标记"
        val a = LatexDisplayFormatter.formatAnnotated(src)
        assertTrue(a.annotations.isEmpty())
        assertEquals(src, a.text)
    }
}
