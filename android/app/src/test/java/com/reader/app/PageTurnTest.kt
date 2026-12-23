package com.reader.app

import android.text.StaticLayout
import android.text.TextPaint
import com.reader.app.ui.screens.pageTurnTarget
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageTurnTest {
  private val text = (1..400).joinToString(" ") { "word$it" }
  private val layout = StaticLayout.Builder.obtain(text, 0, text.length, TextPaint().apply { textSize = 40f }, 600).setLineSpacing(0f, 1.5f).build()

  @Test fun everyLineIsWholeOnSomePageAndThePagesOverlapByOneLine() {
    val height = 900
    var top = 0
    var lastWhole = -1
    var pages = 0
    while (top + height < layout.height) {
      val whole = (0 until layout.lineCount).filter { layout.getLineTop(it) >= top && layout.getLineBottom(it) <= top + height }
      assertTrue("a line was skipped", whole.first() <= lastWhole + 1)
      lastWhole = whole.last()
      val next = pageTurnTarget(layout, top, height, true)
      assertEquals("the last whole line leads the next page", layout.getLineTop(lastWhole), next)
      assertTrue(next > top)
      top = next
      assertTrue(++pages < 100)
    }
    assertTrue(pages > 5)
  }

  @Test fun aWholePictureIsNotRepeated() {
    val words = android.text.SpannableString("$text\n[A cat]\n$text")
    val at = words.indexOf("[A cat]")
    val frame = com.reader.app.ui.screens.PictureFrame(emptyMap(), kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), 2f, 1200).apply { width = 600; spacing = 1.5f }
    words.setSpan(com.reader.app.ui.screens.PictureSpan(com.reader.app.ui.screens.ArticlePicture("a", 600, 500, java.io.File("/nowhere")), "[A cat]", frame, 0), at, at + 7, 33)
    val layout = StaticLayout.Builder.obtain(words, 0, words.length, TextPaint().apply { textSize = 40f }, 600).setLineSpacing(0f, 1.5f).build()
    val line = layout.getLineForOffset(at)
    val height = 900
    // The picture is the last whole line of this page.
    val top = layout.getLineBottom(line) - height + 10
    assertEquals(layout.getLineBottom(line), pageTurnTarget(layout, top, height, true))
    // And backwards from a page that begins with it.
    val back = pageTurnTarget(layout, layout.getLineTop(line), height, false)
    assertTrue(back + height in layout.getLineTop(line)..layout.getLineTop(line) + 60)
  }

  @Test fun backLeadsToTheSamePages() {
    val height = 900
    val first = pageTurnTarget(layout, 0, height, true)
    val second = pageTurnTarget(layout, first, height, true)
    assertEquals(first, pageTurnTarget(layout, second, height, false))
    assertTrue(pageTurnTarget(layout, first, height, false) <= 0)
  }
}
