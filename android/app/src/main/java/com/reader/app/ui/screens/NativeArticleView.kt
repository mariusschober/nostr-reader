package com.reader.app.ui.screens

import androidx.core.view.doOnPreDraw
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.*
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.reader.app.R
import com.reader.app.core.*
import com.reader.app.cursor.SemanticCursor
import com.reader.app.prefs.ArticleFont
import com.reader.app.prefs.ReaderSettings
import java.util.UUID
import com.reader.app.ui.ArticleAction
import com.reader.app.ui.Triage

/** A single selectable native surface per bounded article part. No editing or clipboard reads. */
class NativeArticleView(context: Context) : FrameLayout(context) {
  private class SelectionText(context: Context) : TextView(context) {
    var changed: ((Int, Int) -> Unit)? = null
    var scrolled: ((scrollY: Int, viewportHeight: Int) -> Unit)? = null
    var pictures: PictureFrame? = null
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
      pictures?.width = MeasureSpec.getSize(widthSpec) - totalPaddingLeft - totalPaddingRight
      super.onMeasure(widthSpec, heightSpec)
    }
    /** The text whose pictures have been looked up; null to look again. */
    var searched: CharSequence? = null
    private var spans: List<Pair<PictureSpan, Int>> = emptyList()
    override fun onDraw(canvas: Canvas) {
      super.onDraw(canvas)
      val frame = pictures ?: return
      val layout = layout ?: return
      if (searched !== text) {
        val all = text as? Spanned
        spans = all?.getSpans(0, all.length, PictureSpan::class.java)?.map { it to all.getSpanStart(it) }.orEmpty()
        searched = text
      }
      if (spans.isEmpty()) return
      val from = scrollY - totalPaddingTop
      val shown = HashSet<String>()
      canvas.save()
      canvas.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
      for ((span, start) in spans) {
        val line = layout.getLineForOffset(start)
        val top = layout.getLineTop(line)
        if (top >= from + height || layout.getLineBottom(line) <= from) continue
        shown += span.picture.src
        span.paint(canvas, top)
      }
      canvas.restore()
      frame.trim(shown)
    }
    /**
     * A text view that gets the focus back puts its unseen cursor where it was last tapped and scrolls
     * there, for example when a picture closes. Only the reader moves the page; a selection may.
     */
    override fun bringPointIntoView(offset: Int): Boolean = selectionStart != selectionEnd && super.bringPointIntoView(offset)
    override fun bringPointIntoView(offset: Int, requestRectWithoutFocus: Boolean): Boolean =
      selectionStart != selectionEnd && super.bringPointIntoView(offset, requestRectWithoutFocus)
    override fun onSelectionChanged(start: Int, end: Int) {
      super.onSelectionChanged(start, end)
      changed?.invoke(start, end)
    }
    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
      super.onScrollChanged(x, y, oldX, oldY)
      if (y != oldY) scrolled?.invoke(y, height)
    }
  }
  private val body = SelectionText(context)
  private val swipeLabel = TextView(context)
  private var projection: RenderedProjection? = null
  private var lastReadableOffset = 0
  private var documentId = ""
  private var actionMode: ActionMode? = null
  private var selectionSession: String? = null
  /** Body offsets the current session already owns; a drag only reshapes this. */
  private var sessionRange: IntRange? = null
  private var selectionSequence = 0L
  private var selectionCommitted = false
  /**
   * ActionMode may be recreated while Android is moving a selection handle. We
   * keep the committed bit out of the live callback while the old mode is
   * being torn down, then restore it only until a fresh article selection
   * begins. A new gesture clears this candidate before a new ordinary
   * selection can inherit an old saved session.
   */
  private var pendingActionModeContinuation = false
  private var pendingCommittedContinuation = false
  private var pendingSelection: Runnable? = null
  private var pen = false
  private var heldWord: IntRange? = null
  private var restoring = false
  private var monoMarks: List<NativeMark> = emptyList()
  private var markRanges: List<NativeMark> = emptyList()
    set(value) {
      field = value
      monoMarks = value.filter { it.edge != "none" }
      monoRunLayout = null
    }
  var onSelection: (String, Long, IntRange) -> Unit = { _, _, _ -> }
  /**
   * Final-commit bridge for a completed pen gesture. The UI persists the
   * acknowledged session's range and calls `ack(true)` on success; the native
   * selection is cleared only for that session. On failure (`ack(false)` or no
   * ack) the recoverable range stays on screen for a retry.
   */
  var onSettle: (session: String, range: IntRange, ack: (Boolean) -> Unit) -> Unit = { _, _, ack -> ack(true) }
  private val penSettlement = PenSettlementPolicy()
  /**
   * Set when a pen gesture is cancelled from outside (Back, navigation, Undo).
   * The pointer can still be down, so the platform may re-establish the native
   * selection after it is cleared; the release must therefore be ignored until
   * the next ACTION_DOWN starts a genuinely new gesture.
   */
  private var gestureAbandoned = false
  var onCursor: (SemanticCursor, Float) -> Unit = { _, _ -> }
  var onMark: (List<String>) -> Unit = {}
  var onLink: (String) -> Unit = {}
  internal fun activateLink(target: String) { if (!pen) onLink(target) }
  var onTap: () -> Unit = {}
  /** Taps near the left and right edge turn the page instead of showing the controls. */
  var edgeTaps = false
  /** A page turn at the very end (true) or beginning (false) of this part. */
  var onBeyond: (forward: Boolean) -> Unit = {}
  private var tapStopsFling = false
  var gestureActive = false
    private set
  /** E-ink / reduced motion: swap the swipe-settle animation for an instant snap. */
  var reducedMotion = false
  /** Black and white only: rules in tables are solid, not see-through. */
  var monochrome = false
    set(value) { field = value; pictures?.monochrome = value }
  var onTable: (Int) -> Unit = {}
  var onPicture: (ProjectedPicture) -> Unit = {}
  /** The pictures the text was built with, or null for text only. */
  var pictures: PictureFrame? = null
    set(value) {
      if (field === value) return
      field?.changed = {}
      field = value
      body.pictures = value
      value?.changed = { fitPictures() }
    }
  private val fitLater = Runnable { fitPictures() }
  /**
   * Gives room to pictures that came after the text was shown. Selection and highlights stay, and so
   * does the line at the top of the screen. Never under a moving finger or page.
   */
  private fun fitPictures() {
    removeCallbacks(fitLater)
    body.invalidate()
    val frame = pictures ?: return
    val text = body.text as? Spannable ?: return
    val value = projection?.takeIf { it.text.length == text.length } ?: return
    val missing = value.pictures.filter { it.end > it.start && frame.of(it) != null && text.getSpans(it.start, it.end, PictureSpan::class.java).isEmpty() }
    if (missing.isEmpty()) return
    if (gestureActive || restoring || !fling.isFinished) { postDelayed(fitLater, 250); return }
    val layout = body.layout
    val top = body.scrollY - body.totalPaddingTop
    val line = layout?.getLineForVertical(top.coerceAtLeast(0))
    val passage = line?.let(layout::getLineStart)
    val within = if (line == null) 0 else top - layout.getLineTop(line)
    val atTop = body.scrollY <= 0
    missing.forEach { text.addPicture(it, value, frame, resources.displayMetrics.density) }
    body.searched = null
    body.requestLayout()
    if (passage == null || atTop) return
    val generation = displayGeneration
    restoring = true
    body.doOnPreDraw {
      if (generation != displayGeneration) return@doOnPreDraw
      restoring = false
      val now = body.layout ?: return@doOnPreDraw
      body.scrollTo(0, (now.getLineTop(now.getLineForOffset(passage)) + within + body.totalPaddingTop).coerceIn(0, maxScrollY()))
      onAtEnd(isAtEnd())
    }
  }
  /** Viewport position for overlay affordances (e.g. back-to-top). */
  var onAtEnd: (Boolean) -> Unit = {}
  var onViewport: (scrollY: Int, viewportHeight: Int) -> Unit = { _, _ -> }

  var onArticleSwipe: (ArticleAction) -> Unit = {}
  var onSwipeProgress: (Float, Boolean) -> Unit = { _, _ -> }
  var articleList: String? = null
  var deleteTint: Int = 0xFFAF3029.toInt()
  /**
   * Explicit edge color for monochrome saved-mark underlines, resolved by the
   * reader's presentation (black on the white ground, white on the dark
   * ground). The platform default of a hard-coded black rule made dark
   * monochrome edges invisible.
   */
  var monoEdgeColor: Int = android.graphics.Color.BLACK
    set(value) {
      if (field != value) {
        field = value
        if (monoMarks.isNotEmpty()) invalidate()
      }
    }
  private var swipeX = 0f
  private var swipeY = 0f
  private var swipeEligible = false
  private var swiping = false
  private var swipeArmed = false
  private val fling = OverScroller(context)
  private val touchConfig = ViewConfiguration.get(context)
  private var velocity: VelocityTracker? = null
  private var flingEligible = false
  private val flingFrame = object : Runnable {
    override fun run() {
      if (reducedMotion || pen || hasSelection() || !isAttachedToWindow) { stopFling(); return }
      if (fling.computeScrollOffset()) {
        body.scrollTo(body.scrollX, fling.currY.coerceIn(0, maxScrollY()))
        postOnAnimation(this)
      }
    }
  }

  private fun hasSelection() = actionMode != null || body.selectionStart != body.selectionEnd
  private fun validSelection(start: Int, endExclusive: Int): Boolean =
    start >= 0 && endExclusive > start && endExclusive <= body.length()
  private fun maxScrollY() = ((body.layout?.height ?: 0) + body.totalPaddingTop + body.totalPaddingBottom - body.height).coerceAtLeast(0)
  private fun isAtEnd(): Boolean {
    val layout = body.layout ?: return false
    if (body.height <= 0) return false
    // TextView can stop before trailing blank lines and extra line spacing.
    // Completion follows the last visible text line, not that empty padding.
    val line = layout.getLineForOffset(lastReadableOffset)
    val textBottom = layout.getLineBaseline(line) + layout.getLineDescent(line) + body.totalPaddingTop
    return body.scrollY + body.height - body.totalPaddingBottom >= textBottom - dp(2)
  }
  /** The last line is on screen, in an article that had to be scrolled to get there. */
  fun finished(): Boolean = maxScrollY() > 0 && isAtEnd()

  /**
   * One screen on or back, without movement in between, which e-ink cannot show cleanly.
   * The last whole line of the old screen becomes the first of the new one.
   */
  fun turnPage(forward: Boolean) {
    stopFling()
    val layout = body.layout ?: return
    if (body.height <= 0) return
    // A selection would pull the page back to itself.
    if (hasSelection()) clearSelection()
    if (forward && (maxScrollY() == 0 || isAtEnd()) || !forward && body.scrollY <= 0) { onBeyond(forward); return }
    // Once it is scrolled, a text view draws no text in its padding: that much less of the text is on screen.
    val target = pageTurnTarget(layout, body.scrollY, body.height - body.totalPaddingTop - body.totalPaddingBottom, forward)
    body.scrollTo(0, target.coerceIn(0, maxScrollY()))
    onAtEnd(isAtEnd())
  }

  /** Whether a tap is in the empty space before or after the words of its line; the nearest letter is not meant then. */
  private fun besideLine(x: Float, y: Float): Boolean {
    val layout = body.layout ?: return false
    val line = layout.getLineForVertical((y.toInt() + body.scrollY - body.totalPaddingTop).coerceAtLeast(0))
    val at = x - body.totalPaddingLeft
    return at < layout.getLineLeft(line) - dp(12) || at > layout.getLineRight(line) + dp(12)
  }

  /** Where the picture stands whose line is at height [y] of the view. */
  private fun pictureAt(y: Float): Int? {
    val layout = body.layout ?: return null
    val at = y.toInt() + body.scrollY - body.totalPaddingTop
    if (at < 0 || at >= layout.height) return null
    return layout.pictureStart(layout.getLineForVertical(at))
  }

  private fun stopFling() { fling.forceFinished(true); removeCallbacks(flingFrame) }

  /** Animated return to the article start (back-to-top bubble). */
  fun smoothScrollToTop() {
    stopFling()
    if (reducedMotion || body.scrollY <= 0 || maxScrollY() <= 0) {
      body.scrollTo(0, 0)
      return
    }
    fling.fling(0, body.scrollY, 0, -12000, 0, 0, 0, maxScrollY())
    postOnAnimation(flingFrame)
  }
  private fun recycleVelocity() { velocity?.recycle(); velocity = null; flingEligible = false }

  private var fromMargin = false
  /**
   * The margin beside the text belongs to the page: a thumb rests there to turn it or to scroll. The
   * text view would not hear of it, so the touch counts as one at the edge of the text.
   */
  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    val start = event.actionMasked == MotionEvent.ACTION_DOWN
    if (start) fromMargin = body.width > 2 && (event.x < body.left || event.x >= body.right)
    if (!fromMargin) return dispatchArticleTouch(event)
    val inside = MotionEvent.obtain(event)
    inside.offsetLocation(event.x.coerceIn(body.left + 1f, body.right - 1f) - event.x, 0f)
    // Resting there selects nothing.
    return dispatchArticleTouch(inside).also { inside.recycle(); if (start) body.cancelLongPress() }
  }

  private fun dispatchArticleTouch(event: MotionEvent): Boolean {
    val dx = event.x - swipeX
    val dy = event.y - swipeY
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        heldWord = null
        penSettlement.beginGesture()
        gestureActive = true
        gestureAbandoned = false
        // A finger that only stops the moving text asks for nothing else.
        tapStopsFling = !fling.isFinished
        stopFling()
        recycleVelocity()
        velocity = VelocityTracker.obtain().also { it.addMovement(event) }
        flingEligible = !pen && !hasSelection()
        swipeX = event.x; swipeY = event.y; swiping = false; swipeArmed = false
        if (pendingActionModeContinuation && actionMode == null) {
          // A touch delivered to the article while no ActionMode is active is
          // the fresh-selection boundary. Handle popups continue through the
          // platform controller and do not dispatch this parent event, so
          // their ActionMode recreation retains the candidate below. A new
          // ordinary long-press, including one overlapping the old passage,
          // receives a fresh session and stays unsaved until Highlight.
          pendingActionModeContinuation = false
          pendingCommittedContinuation = false
          selectionSession = null; sessionRange = null; lastSelection = null
          selectionCommitted = false
        }
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(this)
          ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemGestures())
        val edge = maxOf(dp(24), insets?.left ?: 0, insets?.right ?: 0)
        val at = body.getOffsetForPosition(event.x - paddingLeft, event.y)
        val link = projection?.styles?.any { (it.style == TextStyle.LINK || it.style == TextStyle.FOOTNOTE_REF) && at >= it.start && at < it.end } == true
        // A horizontal drag over code or a table is a content gesture, even
        // when this particular block fits the viewport without horizontal scroll.
        val horizontalContent = projection?.blocks?.any {
          it.kind in setOf(TextKind.CODE, TextKind.TABLE) && at >= it.start && at < it.end
        } == true
        swipeEligible = articleList != null && !pen && actionMode == null && body.selectionStart == body.selectionEnd &&
          event.x > edge && event.x < width - edge && !link && !horizontalContent
      }
      MotionEvent.ACTION_POINTER_DOWN -> { swipeEligible = false; flingEligible = false }
      MotionEvent.ACTION_MOVE -> {
        velocity?.addMovement(event)
        if (pen || hasSelection()) flingEligible = false
        // At its end a text cannot follow the finger, and then a slow swipe would count as holding still.
        else if (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) > touchConfig.scaledTouchSlop) body.cancelLongPress()
        if (pen || actionMode != null || body.selectionStart != body.selectionEnd) swipeEligible = false
        if (!swiping && kotlin.math.abs(dy) > dp(12)) swipeEligible = false
        if (!swiping && swipeEligible && kotlin.math.abs(dx) > dp(20) && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.7f &&
          (ArticleAction.forArticle(articleList, dx > 0) != null)) {
          swiping = true
          flingEligible = false
          val cancel = MotionEvent.obtain(event); cancel.action = MotionEvent.ACTION_CANCEL
          super.dispatchTouchEvent(cancel); cancel.recycle()
        }
        if (swiping) {
          val action = ArticleAction.forArticle(articleList, dx > 0)
          val allowed = action != null
          val offset = if (allowed && swipeEligible) dx.coerceIn(-width.toFloat(), width.toFloat()) else 0f
          body.translationX = offset
          val armed = ArticleAction.commits(action, offset, width.toFloat())
          if (armed && !swipeArmed) {
            if (action == ArticleAction.Delete) com.reader.app.ui.Haptics.destructiveArm(this)
            else com.reader.app.ui.Haptics.swipeArm(this)
          }
          swipeArmed = armed
          swipeLabel.layoutParams = LayoutParams(kotlin.math.abs(offset).toInt().coerceAtLeast(1), LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER_VERTICAL or (if (offset > 0) android.view.Gravity.LEFT else android.view.Gravity.RIGHT))
          swipeLabel.gravity = android.view.Gravity.CENTER
          val icon = context.getDrawable(when (action) { ArticleAction.Delete -> R.drawable.ic_swipe_delete; ArticleAction.Unarchive -> R.drawable.ic_swipe_unarchive; ArticleAction.Later -> R.drawable.ic_swipe_later; else -> R.drawable.ic_swipe_archive })?.mutate()
          val tint = if (action == ArticleAction.Delete) deleteTint else body.currentTextColor
          swipeLabel.setTextColor(tint)
          icon?.setTint(tint)
          swipeLabel.setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null)
          swipeLabel.compoundDrawablePadding = dp(8)
          swipeLabel.text = if (offset == 0f) "" else if (armed) action?.releaseLabel else action?.label
          onSwipeProgress(offset / width.coerceAtLeast(1), armed)
          return true
        }
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (swiping) {
        val commit = event.actionMasked == MotionEvent.ACTION_UP && swipeEligible && swipeArmed
        val later = body.translationX > 0
        body.animate().translationX(0f).setDuration(if (reducedMotion) 0L else 160L).start()
        swiping = false; swipeEligible = false; swipeArmed = false
        swipeLabel.text = ""
        swipeLabel.setCompoundDrawablesWithIntrinsicBounds(null, null, null, null)
        onSwipeProgress(0f, false)
        if (commit) {
          com.reader.app.ui.Haptics.commit(this)
          ArticleAction.forArticle(articleList, later)?.let { reportCursor(); onArticleSwipe(it) }
        }
        recycleVelocity()
        return true
      }
    }
    // Android's selectable TextView owns touch scrolling and native handles;
    // its movement method has no kinetic scroll. Add only post-release motion
    // to that same viewport, never a surrounding ScrollView or touch interceptor.
    // UP can collapse or replace a held selection. Capture the last user-adjusted
    // range before handing the release to TextView.
    val releasingPen = event.actionMasked == MotionEvent.ACTION_UP && pen && gestureActive && !gestureAbandoned
    val releaseRange = if (releasingPen && validSelection(body.selectionStart, body.selectionEnd)) {
      body.selectionStart until body.selectionEnd
    } else null
    val handled = super.dispatchTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_UP) {
      gestureActive = false
      onViewport(body.scrollY, body.height)
      onAtEnd(isAtEnd())
      velocity?.addMovement(event)
      if (!reducedMotion && flingEligible && !pen && !hasSelection() && kotlin.math.abs(dy) > touchConfig.scaledTouchSlop &&
        kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.7f) {
        velocity?.computeCurrentVelocity(1000, touchConfig.scaledMaximumFlingVelocity.toFloat())
        val speed = -(velocity?.yVelocity ?: 0f)
        if (kotlin.math.abs(speed) >= touchConfig.scaledMinimumFlingVelocity) {
          fling.fling(0, body.scrollY, 0, speed.toInt(), 0, 0, 0, maxScrollY())
          postOnAnimation(flingFrame)
        }
      }
      recycleVelocity()
      // A completed continuous-highlighting gesture commits once, on release.
      // A gesture abandoned from outside (Back, navigation) commits nothing and
      // must not leave its range painted.
      if (pen) { if (gestureAbandoned) abandonPenGesture() else settlePenGesture(releaseRange) }
    } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
      gestureActive = false; stopFling(); recycleVelocity(); onViewport(body.scrollY, body.height)
      // Cancellation saves nothing from the cancelled gesture, and leaves no
      // range painted once the finger is gone.
      if (pen) abandonPenGesture()
    }
    return handled
  }

  init {
    clipToPadding = false
    swipeLabel.textSize = 16f
    addView(swipeLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    body.setTextIsSelectable(true)
    body.isVerticalScrollBarEnabled = true
    body.linksClickable = false
    body.setLineSpacing(0f, 1.35f)
    // Bidirectional text: first-strong paragraph direction (Arabic/Hebrew
    // paragraphs align right automatically) with high-quality breaking for
    // CJK line wraps. Deliberately view-layer only: no projection/text
    // change, so highlight anchors and offsets are untouched.
    body.textDirection = android.view.View.TEXT_DIRECTION_FIRST_STRONG_LTR
    // High-quality breaking is API 29+; older runtimes keep the default
    // strategy (same rendering as before this change).
    if (android.os.Build.VERSION.SDK_INT >= 29) {
      body.breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
    }
    // Scaffold already places the reading dock outside this viewport. Keep
    // modest vertical insets so the last line breathes cleanly above the dock.
    body.setPadding(0, dp(8), 0, dp(28))
    // Native selection handles scroll the TextView's own viewport. A tall
    // wrap-content TextView inside a ScrollView hides that viewport boundary
    // from Android's handle controller and prevents edge autoscrolling.
    addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    body.changed = { start, end -> selectionChanged(start, end) }
    body.scrolled = { y, h ->
      if (!body.isInLayout) {
        // Edge rules are drawn by this parent over the scrolling TextView;
        // invalidate it whenever the child viewport moves so cached runs are
        // translated with the glyphs on hardware and software canvases.
        if (monoMarks.isNotEmpty()) invalidate()
        onViewport(y, h)
        if (!restoring && h > 0) onAtEnd(isAtEnd())
      }
    }
    body.setOnLongClickListener {
      // Android can select a word on DOWN after a previous save, then start a system
      // text drag on long-press. The system cancels our gesture and consumes its UP.
      // Keep this pen gesture inside the article, including when it overlaps an old quote.
      if (pen && gestureActive && validSelection(body.selectionStart, body.selectionEnd)) {
        val at = body.getOffsetForPosition(swipeX - paddingLeft, swipeY)
        if (at in body.selectionStart until body.selectionEnd && claimSelectedWord(at)) {
          return@setOnLongClickListener true
        }
      }
      // A second long-press is a new intentional selection even when Android
      // keeps the existing ActionMode alive. Flush the old pen/committed range
      // once, clear its owner, and return false so TextView retains its native
      // selection handles and default long-press behavior.
      if (actionMode != null || body.selectionStart != body.selectionEnd || selectionSession != null) {
        flushSelection()
        resetSelectionOwner()
      }
      false
    }
    body.customSelectionActionModeCallback = object : ActionMode.Callback {
      override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        stopFling()
        val start = body.selectionStart
        val end = body.selectionEnd
        val previousSession = selectionSession
        val previousRange = sessionRange
        val previousCommitted = pendingCommittedContinuation || selectionCommitted
        val continuingHandle = pendingActionModeContinuation &&
          previousSession != null && previousRange != null &&
          (!validSelection(start, end) || selectionRangesOverlap(previousRange, start, end))
        // Pen selection can notify onSelectionChanged before Android creates
        // its ActionMode. Preserve that pre-mode owner instead of minting a
        // second id when the mode finally appears.
        val preModePen = pen && !pendingActionModeContinuation &&
          previousSession != null && previousRange != null && validSelection(start, end)
        pendingActionModeContinuation = false
        pendingCommittedContinuation = false
        actionMode = mode
        if (validSelection(start, end)) {
          // A first ordinary selection starts ownership before the menu is
          // shown. A recreated mode keeps that ownership only when the touch
          // began as a continuation; a new overlapping long-press is a
          // separate gesture and must not autosave an old committed mark.
          if (!continuingHandle && !preModePen) {
            selectionSession = UUID.randomUUID().toString()
            lastSelection = null
          } else if (continuingHandle || preModePen) {
            selectionSession = previousSession
          }
          sessionRange = start until end
          selectionCommitted = continuingHandle && previousCommitted
        } else {
          if (selectionSession == null) selectionSession = UUID.randomUUID().toString()
          selectionCommitted = continuingHandle && previousCommitted
        }
        // A handle can deliver its final range while ActionMode is between
        // instances. Re-arm the same coalesced callback after restoration so
        // that pen and already-committed ordinary selections do not lose the
        // last adjustment merely because onSelectionChanged arrived early.
        if ((continuingHandle || preModePen) && validSelection(start, end) && (pen || selectionCommitted)) {
          selectionChanged(start, end)
        }
        if (pen) {
          // Continuous highlighting: keep the action mode (so handles,
          // magnifier and edge autoscroll keep working) but suppress the
          // floating text-action menu. The dock itself owns the actions.
          menu.clear()
        } else {
          // Ordinary selection: Highlight rides first; Copy/Define/Share stay
          // available. Clearing the menu surrendered the platform dictionary
          // for no gain.
          menu.add(0, HIGHLIGHT_ACTION, 0, "Highlight")
        }
        return true
      }
      override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        // Once highlighted, the handles still move its ends, but the menu no longer covers the text.
        if (pen || selectionCommitted) { menu.clear(); return true }
        return false
      }
      override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        if (item.itemId != HIGHLIGHT_ACTION) return false
        val start = body.selectionStart
        val end = body.selectionEnd
        if (!validSelection(start, end)) return false
        // Establish ownership before the first repository emission. Without
        // this, the first ordinary Highlight click had a null range and the
        // next handle callback minted a second session id.
        if (selectionSession == null) selectionSession = UUID.randomUUID().toString()
        sessionRange = start until end
        selectionCommitted = true
        emitSelection()
        mode.invalidate()
        return true
      }
      override fun onDestroyActionMode(mode: ActionMode) {
        // A delayed teardown of a finished mode must not adopt a newer owner.
        if (actionMode !== mode) return
        flushSelection()
        pendingSelection?.let { removeCallbacks(it) }
        pendingSelection = null
        // The platform may briefly collapse the selection while it tears down
        // the mode for a handle drag. Keep the owner/range candidate whenever
        // this mode had one; a fresh article ACTION_DOWN clears it before a
        // new ordinary or pen selection can inherit it.
        val keepForContinuation = selectionSession != null && sessionRange != null
        val committedForContinuation = selectionCommitted
        pendingActionModeContinuation = keepForContinuation
        pendingCommittedContinuation = committedForContinuation
        actionMode = null
        selectionCommitted = false
        // Keep the id/range as a candidate, but keep the committed bit cleared
        // until onCreate proves that the next touch is an existing-handle
        // recreation. This prevents Copy-only selections from saving later.
      }
    }
    var downX = 0f; var downY = 0f
    body.setOnTouchListener { _, event ->
      val seed = heldWord
      if (seed != null && event.actionMasked == MotionEvent.ACTION_MOVE) {
        val moved = kotlin.math.abs(event.x - downX) > touchConfig.scaledTouchSlop ||
          kotlin.math.abs(event.y - downY) > touchConfig.scaledTouchSlop
        if (moved) {
          val line = body.lineHeight
          if (event.y < line) body.scrollTo(0, (body.scrollY - line).coerceAtLeast(0))
          if (event.y > body.height - line) body.scrollTo(0, (body.scrollY + line).coerceAtMost(maxScrollY()))
          val hit = body.getOffsetForPosition(event.x, event.y).coerceIn(0, body.length())
          android.text.Selection.setSelection(body.text as Spannable, minOf(seed.first, hit), maxOf(seed.last + 1, hit))
        }
        return@setOnTouchListener true
      }
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
        MotionEvent.ACTION_UP -> if (!tapStopsFling && actionMode == null && body.selectionStart == body.selectionEnd &&
          kotlin.math.abs(event.x - downX) < dp(8) && kotlin.math.abs(event.y - downY) < dp(8)) {
          // A picture is one wide character: from its middle on, the nearest text position is the one after it.
          val at = pictureAt(event.y) ?: body.getOffsetForPosition(event.x, event.y)
          val hits = markRanges.filter { it.id != "search-hit" && at >= it.start && at < it.end }.sortedByDescending { it.createdAt }
          val linkStyle = projection?.styles?.lastOrNull { (it.style == TextStyle.LINK || it.style == TextStyle.FOOTNOTE_REF) && at >= it.start && at < it.end }
          val link = linkStyle?.value
          val table = projection?.tables?.indexOfFirst { rows ->
            rows.rows.firstOrNull()?.firstOrNull()?.start?.let { first ->
              at >= first && at < (rows.rows.lastOrNull()?.lastOrNull()?.end ?: first)
            } == true
          } ?: -1
          val atEdge = edgeTaps && (event.x < body.width * EDGE || event.x > body.width * (1 - EDGE))
          val picture = projection?.pictures?.firstOrNull { at >= it.start && at < it.end }?.takeIf { shown ->
            !pen && !atEdge && pictures?.pictures?.get(com.reader.app.nostr.Reader3.pictureKey(shown.url))?.file?.exists() == true
          }
          when {
            // Beside the text there is nothing to open.
            fromMargin -> if (edgeTaps) turnPage(event.x > body.width / 2) else onTap()
            picture == null && table < 0 && besideLine(event.x, event.y) -> when {
              edgeTaps && event.x < body.width * EDGE -> turnPage(false)
              edgeTaps && event.x > body.width * (1 - EDGE) -> turnPage(true)
              else -> onTap()
            }
            hits.isNotEmpty() -> onMark(hits.map { it.id })
            picture != null -> onPicture(picture)
            link != null -> activateLink(link)
            !pen && table >= 0 -> onTable(table)
            // A stationary background tap toggles focus in either mode. A tap
            // on a link or table while highlighting stays inert instead of
            // toggling focus by accident.
            link == null && table < 0 -> when {
              edgeTaps && event.x < body.width * EDGE -> turnPage(false)
              edgeTaps && event.x > body.width * (1 - EDGE) -> turnPage(true)
              else -> onTap()
            }
          }
        }
      }
      false
    }
    body.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
      if (right - left != oldRight - oldLeft) {
        monoRunLayout = null
        updateTableStyles()
      }
      val oldHeight = oldBottom - oldTop
      val newHeight = bottom - top
      // Showing reader controls changes the viewport, never the passage.
      if (!restoring && oldHeight > 0 && newHeight != oldHeight && body.selectionStart == body.selectionEnd) {
        val anchor = pendingViewportAnchor
        val pinEnd = pendingViewportAtEnd
        pendingViewportAnchor = null; pendingViewportAtEnd = false
        val layout = body.layout
        val value = projection
        if (pinEnd) body.scrollTo(0, maxScrollY())
        // The header that comes back at the beginning must not push it away again.
        else if (anchor != null && pendingViewportAtTop) body.scrollTo(0, 0)
        else if (anchor != null && layout != null && value != null) {
          val offset = value.offset(anchor.blockId, anchor.charOffset).coerceIn(0, body.length())
          body.scrollTo(0, (layout.inLine(offset, pendingViewportWithin) + body.paddingTop - newHeight / 3).coerceIn(0, maxScrollY()))
        }
      }
    }
    body.setOnScrollChangeListener { _, _, _, _, _ -> if (!restoring && !body.isInLayout) reportCursor() }
  }

  private var pendingViewportAnchor: SemanticCursor? = null
  private var pendingViewportAtEnd = false
  private var pendingViewportWithin = 0f
  private var pendingViewportAtTop = false
  private fun clearIdleTextCursor() {
    // TextView otherwise brings its initial collapsed cursor (offset zero)
    // into view after a resize, overriding our semantic reading position.
    if (actionMode == null && body.selectionStart == body.selectionEnd) {
      (body.text as? Spannable)?.let { android.text.Selection.removeSelection(it) }
      body.clearFocus()
    }
  }
  /** A picture, table or menu opens over the text. On return the text view would scroll to where it was last tapped. */
  override fun dispatchWindowFocusChanged(hasFocus: Boolean) {
    if (!hasFocus) clearIdleTextCursor()
    super.dispatchWindowFocusChanged(hasFocus)
  }
  fun retainPassageOnLayout(pinEnd: Boolean = false) {
    pendingViewportAnchor = currentCursor(); pendingViewportAtEnd = pinEnd; pendingViewportWithin = withinLine()
    pendingViewportAtTop = body.scrollY <= 8
    clearIdleTextCursor()
  }
  private var displayGeneration = 0L

  fun display(id: String, value: RenderedProjection, text: CharSequence, settings: ReaderSettings,
              foreground: Int, background: Int, margin: Int, initial: SemanticCursor, linkColor: Int = foreground) {
    stopFling()
    val changed = projection !== value || documentId != id
    if (changed) { flushSelection(); clearSelection() }
    monoRunLayout = null
    val saved = if (!changed) currentCursor() else initial
    val within = if (!changed) withinLine() else 0f
    documentId = id
    projection = value
    pictures?.let { it.spacing = settings.lineHeightMultiplier(); it.monochrome = monochrome; it.ground = background }
    body.textSize = settings.fontSizeSp
    body.setLineSpacing(0f, settings.lineHeightMultiplier())
    val font = when (settings.font) {
      ArticleFont.NEWSREADER -> R.font.newsreader_var
      ArticleFont.CRIMSON_PRO -> R.font.crimsonpro_var
      ArticleFont.ASUL -> R.font.asul_regular
      ArticleFont.ATKINSON -> R.font.atkinson_regular
      ArticleFont.ABEEZEE -> R.font.abeezee_regular
      ArticleFont.INTER -> R.font.inter_regular
    }
    // Inter ships a real bold face; the other reading fonts use a synthetic
    // weight of the regular file.
    val boldFont = when (settings.font) {
      ArticleFont.INTER -> R.font.inter_bold
      else -> null
    }
    val base = ResourcesCompat.getFont(context, if (settings.bold && boldFont != null) boldFont else font)
    body.typeface = if (settings.bold && boldFont == null) android.graphics.Typeface.create(base, android.graphics.Typeface.BOLD) else base
    body.setTextColor(foreground)
    body.setLinkTextColor(linkColor)
    setBackgroundColor(background)
    body.setBackgroundColor(background)
    swipeLabel.setTextColor(foreground)
    setPadding(dp(margin), 0, dp(margin), 0)
    val generation = ++displayGeneration
    fun restore() {
      restoring = true
      body.doOnPreDraw {
        if (generation != displayGeneration) return@doOnPreDraw
        try {
          val layout = body.layout
          if (layout != null && saved != null) {
            val offset = value.offset(saved.blockId, saved.charOffset).coerceIn(0, body.length())
            val y = layout.inLine(offset, within) + body.paddingTop - body.height / 3
            val maxY = (layout.height + body.totalPaddingTop + body.totalPaddingBottom - body.height).coerceAtLeast(0)
            body.scrollTo(0, y.coerceIn(0, maxY))
          }
        } finally {
          restoring = false
          if (body.height > 0) { onAtEnd(isAtEnd()); onViewport(body.scrollY, body.height) }
        }
      }
    }
    if (changed) {
      restoring = true
      lastReadableOffset = value.text.indexOfLast { !it.isWhitespace() }.coerceAtLeast(0)
      markRanges = emptyList()
      // Use the same native layout for drawing and handle hit testing. On the TCL,
      // precomputed mixed heading/body spans reported incorrect horizontal positions.
      body.setText(text, TextView.BufferType.SPANNABLE)
      clearIdleTextCursor()
      restore()
      // Those that came while the text was being prepared.
      fitPictures()
    } else restore()
    body.post { updateTableStyles() }
  }

  fun jumpTo(cursor: SemanticCursor) {
    stopFling(); clearSelection()
    val value = projection ?: return
    val layout = body.layout ?: return
    val offset = value.offset(cursor.blockId, cursor.charOffset).coerceIn(0, body.length())
    body.scrollTo(0, (layout.getLineTop(layout.getLineForOffset(offset)) + body.paddingTop - body.height / 3).coerceIn(0, maxScrollY()))
    reportCursor()
    onAtEnd(isAtEnd())
  }

  private fun updateTableStyles() {
    val value = projection ?: return
    if (value.tables.isEmpty()) return
    val text = body.text as? Spannable ?: return
    styleNativeTables(text, value, body.paint, body.width - body.totalPaddingLeft - body.totalPaddingRight, monochrome)
    body.requestLayout()
    body.invalidate()
  }

  fun setPenMode(enabled: Boolean) {
    if (pen == enabled) return
    stopFling()
    penSettlement.invalidate()
    if (!enabled) {
      // Leaving continuous highlighting flushes the final range under its
      // session id, then rotates the session so the next pen entry starts a
      // genuinely new highlight instead of reshaping the previous one.
      flushSelection()
      pendingSelection?.let { removeCallbacks(it) }
      pendingSelection = null
      pendingActionModeContinuation = false
      pendingCommittedContinuation = false
      selectionSession = null; sessionRange = null; lastSelection = null
      selectionCommitted = false
    } else {
      // Entering pen mode must not save a stale normal-mode selection as a
      // highlight. Clear visuals/session without emitting; the next long-press
      // allocates a fresh session.
      pendingSelection?.let { removeCallbacks(it) }
      pendingSelection = null
      pendingActionModeContinuation = false
      pendingCommittedContinuation = false
      selectionSession = null; sessionRange = null; lastSelection = null
      selectionCommitted = false
      actionMode?.finish()
      actionMode = null
      (body.text as? Spannable)?.let { android.text.Selection.removeSelection(it) }
    }
    pen = enabled
    // Any in-flight gesture is gone when the mode changes.
    gestureAbandoned = false
    actionMode?.invalidate()
  }

  fun setMarks(marks: List<NativeMark>) {
    if (marks == markRanges) return
    markRanges = marks
    val text = body.text as? Spannable ?: return
    text.getSpans(0, text.length, SavedBackground::class.java).forEach { text.removeSpan(it) }
    text.getSpans(0, text.length, SavedForeground::class.java).forEach { text.removeSpan(it) }
    // Split overlaps so each character has exactly one opaque foreground/background pair.
    forEachVisibleMark(marks, text.length) { start, end, mark ->
      text.setSpan(SavedBackground(mark.background), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      text.setSpan(SavedForeground(mark.foreground), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
  }

  fun highlightSelection(): Boolean {
    val start = body.selectionStart
    val end = body.selectionEnd
    if (!validSelection(start, end)) return false
    if (selectionSession == null) selectionSession = UUID.randomUUID().toString()
    sessionRange = start until end
    selectionCommitted = true; emitSelection(); return true
  }

  private fun claimSelectedWord(offset: Int): Boolean {
    val value = projection ?: return false
    if (offset !in value.text.indices || value.text[offset].isWhitespace()) return false
    val words = java.text.BreakIterator.getWordInstance(java.util.Locale.getDefault())
    words.setText(value.text)
    val start = words.preceding(offset + 1)
    val end = words.following(offset)
    if (start < 0 || end <= start) return false
    val word = value.range(start, end) ?: return false
    resetSelectionOwner()
    heldWord = word
    android.text.Selection.setSelection(body.text as Spannable, word.first, word.last + 1)
    return true
  }

  private fun resetSelectionOwner(keepAcknowledgedRange: Boolean = false) {
    heldWord = null
    if (!keepAcknowledgedRange) penSettlement.invalidate()
    pendingSelection?.let { removeCallbacks(it) }
    pendingSelection = null
    pendingActionModeContinuation = false
    pendingCommittedContinuation = false
    selectionSession = null
    sessionRange = null
    lastSelection = null
    selectionCommitted = false
  }

  fun clearSelection(): Boolean = clearSelection(keepAcknowledgedRange = false)

  private fun clearSelection(keepAcknowledgedRange: Boolean): Boolean {
    // Preserve a committed ordinary handle adjustment before ending its mode.
    flushSelection()
    val active = actionMode != null || body.selectionStart != body.selectionEnd
    pendingSelection?.let { removeCallbacks(it) }
    val finishedMode = actionMode
    actionMode = null
    finishedMode?.finish()
    (body.text as? Spannable)?.let { android.text.Selection.removeSelection(it) }
    resetSelectionOwner(keepAcknowledgedRange)
    // Cancelling from outside the gesture (Back, dock, navigation, Undo) must
    // also abandon an in-flight pen selection: the pointer is still down, so
    // the platform can re-establish the native selection and the release would
    // otherwise commit a range the user cancelled. The next DOWN starts fresh.
    // Guarded by gestureActive so a settle acknowledgement arriving after the
    // finger is up cannot suppress the following gesture.
    if (pen && gestureActive) gestureAbandoned = true
    return active
  }

  fun currentCursor(): SemanticCursor? {
    val value = projection ?: return null
    val layout = body.layout ?: return null
    val line = layout.getLineForVertical((body.scrollY + body.height / 3 - body.paddingTop).coerceAtLeast(0))
    return value.cursor(documentId, layout.getLineStart(line))
  }

  /** How far into its line the place of [currentCursor] is, 0 to 1. The line of a picture can be as high as the screen. */
  private fun withinLine(): Float {
    val layout = body.layout ?: return 0f
    val at = (body.scrollY + body.height / 3 - body.paddingTop).coerceAtLeast(0)
    val line = layout.getLineForVertical(at)
    return if (layout.pictureStart(line) == null) 0f
      else ((at - layout.getLineTop(line)).toFloat() / (layout.getLineBottom(line) - layout.getLineTop(line)).coerceAtLeast(1)).coerceIn(0f, 1f)
  }

  fun reportCursor() {
    if (restoring) return
    val value = projection ?: return
    val cursor = currentCursor() ?: return
    val at = value.offset(cursor.blockId, cursor.charOffset)
    onCursor(cursor, if (value.text.isEmpty()) 0f else if (finished()) 1f else at.toFloat() / value.text.length)
  }

  private fun selectionChanged(start: Int, end: Int) {
    if (start >= 0 && end > start) stopFling()
    pendingSelection?.let { removeCallbacks(it) }
    pendingSelection = null
    // A collapsed selection (including the transient collapse while a handle is
    // grabbed) does not end the session. The next ActionMode creation decides
    // whether a valid range is a handle continuation or a new gesture.
    if (!validSelection(start, end)) return
    // ActionMode may restore the saved selection after its asynchronous teardown.
    // Leave the TextView callback before clearing any spans and check ownership again.
    if (pen && !gestureActive && penSettlement.ownsSavedRange(start, end)) {
      pendingSelection = Runnable { clearSavedPenSelection() }.also { post(it) }
      return
    }
    // Before ActionMode is created, ordinary Android selection is intentionally
    // unsaved. Do not let a new long-press mutate a committed session while the
    // old mode is being dismissed.
    if (!pen && actionMode == null) return
    if (selectionSession == null) selectionSession = UUID.randomUUID().toString()
    // While this mode owns the selection, the range is the latest actual
    // half-open selection. Replacing it (rather than unioning endpoints) lets a
    // handle shrink a quote as well as extend it.
    sessionRange = start until end
    // Continuous highlighting commits its final half-open range once, on
    // release (see settlePenGesture). Ordinary selections keep the debounced
    // commit so the Android Highlight action still behaves as before. Neither
    // path clears the selection while the finger is still adjusting.
    if (pen) return
    val expectedStart = start; val expectedEnd = end
    pendingSelection = Runnable {
      if (selectionCommitted && body.selectionStart == expectedStart && body.selectionEnd == expectedEnd) emitSelection()
    }.also { postDelayed(it, 100) }
  }

  fun flushSelection() {
    stopFling()
    pendingSelection?.let { removeCallbacks(it) }
    pendingSelection = null
    // A pen gesture commits on release; flushing here would save a partial range
    // when the user cancels by leaving the article mid-gesture.
    if (selectionCommitted) emitSelection()
  }

  /**
   * Commit the final range of a completed continuous-highlighting gesture and
   * settle the selection. Called from ACTION_UP; a scroll (no valid selection)
   * is a no-op. Acknowledgement owns the completed gesture and exact range,
   * independently of Android recreating its ActionMode session owner.
   */
  private fun settlePenGesture(releaseRange: IntRange?) {
    if (!pen || gestureAbandoned) return
    val settled = releaseRange ?: run {
      if (!validSelection(body.selectionStart, body.selectionEnd)) return
      body.selectionStart until body.selectionEnd
    }
    val start = settled.first
    val end = settled.last + 1
    val value = projection ?: return
    val range = value.range(start, end) ?: return
    val session = selectionSession ?: UUID.randomUUID().toString().also { selectionSession = it }
    val settlement = penSettlement.settle(session, start, end) ?: return
    pendingSelection?.let { removeCallbacks(it) }
    pendingSelection = null
    onSettle(session, range) { ok ->
      post {
        if (penSettlement.acknowledge(settlement, ok, body.selectionStart, body.selectionEnd, gestureActive)) {
          clearSavedPenSelection()
        }
      }
    }
  }

  private fun clearSavedPenSelection() {
    if (gestureActive || !penSettlement.ownsSavedRange(body.selectionStart, body.selectionEnd)) return
    body.clearFocus()
    clearSelection(keepAcknowledgedRange = true)
  }

  private var lastSelection: Pair<String, IntRange>? = null
  /**
   * Abandons an in-flight pen gesture: the release that follows commits nothing
   * and the range is cleared from the screen. Mirrors the session reset in
   * [setPenMode] so a cancelled gesture cannot reshape the next one.
   */
  private fun abandonPenGesture() {
    gestureAbandoned = true
    pendingSelection?.let { removeCallbacks(it) }
    pendingSelection = null
    pendingActionModeContinuation = false
    pendingCommittedContinuation = false
    selectionSession = null; sessionRange = null; lastSelection = null
    selectionCommitted = false
    penSettlement.invalidate()
    val finishedMode = actionMode
    actionMode = null
    finishedMode?.finish()
    (body.text as? Spannable)?.let { android.text.Selection.removeSelection(it) }
  }

  private fun emitSelection() {
    val value = projection ?: return
    if (body.selectionStart < 0 || body.selectionEnd < 0) return
    val range = value.range(body.selectionStart, body.selectionEnd) ?: return
    val session = selectionSession ?: UUID.randomUUID().toString().also { selectionSession = it }
    if (lastSelection == (session to range)) return
    lastSelection = session to range
    onSelection(session, ++selectionSequence, range)
  }

  override fun onDetachedFromWindow() {
    recycleVelocity()
    flushSelection()
    reportCursor()
    pendingSelection?.let { removeCallbacks(it) }
    super.onDetachedFromWindow()
  }
  private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
  private var monoRunLayout: Layout? = null
  private var monoWindow: IntRange = IntRange.EMPTY
  private var monoRuns: List<NativeMonoVisualRun> = emptyList()
  private var monoEffectsDensity = 0f
  private var monoDashEffect: android.graphics.DashPathEffect? = null
  private var monoDotEffect: android.graphics.DashPathEffect? = null
  private val monoEdgePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    color = android.graphics.Color.BLACK
    style = android.graphics.Paint.Style.STROKE
  }
  override fun dispatchDraw(canvas: android.graphics.Canvas) {
    super.dispatchDraw(canvas)
    drawMonoEdges(canvas)
  }
  /**
   * Monochrome saved-mark edge styles drawn from the native Layout's visual
   * selection path. Each line is clipped to its own selected runs, so a mark
   * that wraps or contains bidi text never bridges an unselected paragraph or
   * uses the next line's caret as its endpoint. This is drawing-only: text,
   * projection offsets and quote anchors remain untouched.
   */
  private fun drawMonoEdges(canvas: android.graphics.Canvas) {
    if (monoMarks.isEmpty()) return
    val layout = body.layout ?: return
    if (body.text.isEmpty() || body.height <= 0 || layout.lineCount == 0) return
    val viewportTop = body.scrollY - body.paddingTop
    val first = layout.getLineForVertical(viewportTop.coerceAtLeast(0))
    val last = layout.getLineForVertical((viewportTop + body.height).coerceAtLeast(0))
    if (monoRunLayout !== layout || first !in monoWindow || last !in monoWindow) {
      // Cache one screen above and below so ordinary scrolling reuses the same paths.
      val margin = last - first + 1
      monoWindow = (first - margin).coerceAtLeast(0)..(last + margin).coerceAtMost(layout.lineCount - 1)
      monoRunLayout = layout
      monoRuns = nativeMonoViewportRuns(body.text, monoMarks, layout, monoWindow)
    }
    if (monoRuns.isEmpty()) return
    val density = resources.displayMetrics.density
    val stroke = 1.5f * density
    if (monoEffectsDensity != density) {
      monoEffectsDensity = density
      monoDashEffect = android.graphics.DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
      monoDotEffect = android.graphics.DashPathEffect(floatArrayOf(1.5f * density, 4f * density), 0f)
    }
    val contentLeft = body.left + body.paddingLeft
    monoEdgePaint.color = monoEdgeColor
    canvas.save()
    canvas.clipRect(body.left.toFloat(), body.top.toFloat(), (body.left + body.width).toFloat(), (body.top + body.height).toFloat())
    for (run in monoRuns) {
      val runTop = body.top + body.paddingTop + layout.getLineTop(run.line) - body.scrollY
      val runBottom = body.top + body.paddingTop + layout.getLineBottom(run.line) - body.scrollY
      if (runBottom < body.top || runTop > body.bottom) continue
      val left = (run.left + contentLeft - body.scrollX).coerceAtLeast(body.left.toFloat())
      val right = (run.right + contentLeft - body.scrollX).coerceAtMost((body.left + body.width).toFloat())
      if (right - left < 2f) continue
      // Two full 1.5dp strokes can merge in the narrowest Comfort gaps on
      // dense displays. A slightly finer double rule keeps a real paper-like
      // separation while remaining above a physical pixel on e-ink.
      val ruleStroke = if (run.edge == "double") maxOf(1f, stroke * 0.68f) else stroke
      if (run.edge == "box") {
        monoEdgePaint.pathEffect = null
        monoEdgePaint.strokeWidth = stroke
        canvas.drawRect(left, runTop + stroke, right, runBottom - stroke, monoEdgePaint)
        continue
      }
      val ys = nativeMonoUnderlineOffsets(
        layout = layout,
        line = run.line,
        edge = run.edge,
        stroke = ruleStroke,
        density = density,
        lastInset = body.paddingBottom.toFloat(),
        text = body.text,
        paint = body.paint,
      ) ?: continue
      val yOffset = body.top + body.paddingTop - body.scrollY
      monoEdgePaint.strokeWidth = ruleStroke
      when (run.edge) {
        "solid" -> {
          monoEdgePaint.pathEffect = null
          monoEdgePaint.strokeCap = android.graphics.Paint.Cap.SQUARE
          canvas.drawLine(left, ys.first + yOffset, right, ys.first + yOffset, monoEdgePaint)
        }
        "double" -> {
          monoEdgePaint.pathEffect = null
          monoEdgePaint.strokeCap = android.graphics.Paint.Cap.SQUARE
          canvas.drawLine(left, ys.first + yOffset, right, ys.first + yOffset, monoEdgePaint)
          ys.second?.let { canvas.drawLine(left, it + yOffset, right, it + yOffset, monoEdgePaint) }
        }
        "dashed" -> {
          monoEdgePaint.pathEffect = monoDashEffect
          monoEdgePaint.strokeCap = android.graphics.Paint.Cap.BUTT
          canvas.drawLine(left, ys.first + yOffset, right, ys.first + yOffset, monoEdgePaint)
          monoEdgePaint.pathEffect = null
        }
        "dotted" -> {
          monoEdgePaint.pathEffect = monoDotEffect
          monoEdgePaint.strokeCap = android.graphics.Paint.Cap.ROUND
          canvas.drawLine(left, ys.first + yOffset, right, ys.first + yOffset, monoEdgePaint)
          monoEdgePaint.pathEffect = null
        }
      }
    }
    canvas.restore()
  }

  companion object {
    private const val HIGHLIGHT_ACTION = 0x52454144
    private const val EDGE = .22f
  }
}

/**
 * Return safe baseline-relative Y positions for a monochrome mark edge.
 *
 * Layout.getLineBottom(line, false) is the metric edge without paragraph
 * line-spacing on API 34 and newer. It includes the actual line's metric
 * spans, so descenders and mixed heading/body fonts remain below the rule.
 * Older releases derive the descent from the TextPaint and every
 * MetricAffectingSpan run on that line, deliberately excluding added layout
 * spacing. The next line's top (or the final text inset) bounds the reserved
 * interline gap.
 * This helper is independent of the view so the geometry contract can be
 * exercised against a real Layout in a compact instrumented test.
 */
internal fun nativeMonoUnderlineOffsets(
  layout: Layout,
  line: Int,
  edge: String,
  stroke: Float,
  density: Float,
  lastInset: Float,
  text: CharSequence,
  paint: TextPaint,
): Pair<Float, Float?>? {
  if (line !in 0 until layout.lineCount || stroke <= 0f || density <= 0f) return null
  val baseline = layout.getLineBaseline(line).toFloat()
  val glyphBottom = if (android.os.Build.VERSION.SDK_INT >= 34) {
    // Do not max with baseline + getLineDescent here: that value includes the
    // layout's added line spacing on affected releases and collapses the gap.
    layout.getLineBottom(line, false).toFloat()
  } else {
    baseline + nativeMonoFallbackLineDescent(layout, line, text, paint)
  }
  val lower = if (line < layout.lineCount - 1) layout.getLineTop(line + 1).toFloat()
    else (layout.height + lastInset).toFloat()
  val gap = lower - glyphBottom
  if (gap < stroke * 0.9f) return null
  val firstOffset = minOf(gap * 0.38f, maxOf(stroke * 0.7f, density))
  val first = glyphBottom + firstOffset
  if (first + stroke * 0.5f > lower) return null
  if (edge != "double") return first to null
  val available = lower - first - stroke * 0.65f
  if (available < stroke * 0.8f) return first to null
  val second = minOf(first + 3f * density, lower - stroke * 0.5f)
  return if (second - first >= stroke * 0.7f) first to second else first to null
}

/**
 * The descent that belongs to the glyphs on one line on API < 34. Layout's
 * public line descent is allowed to include paragraph spacing on those
 * releases, so measure the actual TextPaint and each metric-affecting span
 * run instead. The pure max helper is intentionally separate for a small
 * SDK-independent regression test.
 */
internal fun nativeMonoFallbackDescent(baseDescent: Float, spanDescents: Iterable<Float>): Float =
  maxOf(baseDescent, spanDescents.maxOrNull() ?: baseDescent)

private fun nativeMonoFallbackLineDescent(layout: Layout, line: Int, text: CharSequence, paint: TextPaint): Float {
  val baseDescent = paint.fontMetricsInt.descent.toFloat()
  if (text !is Spanned) return baseDescent
  val lineStart = layout.getLineStart(line).coerceIn(0, text.length)
  val lineEnd = layout.getLineVisibleEnd(line).coerceIn(lineStart, text.length)
  if (lineEnd <= lineStart) return baseDescent
  val spans = text.getSpans(lineStart, lineEnd, MetricAffectingSpan::class.java)
  if (spans.isEmpty()) return baseDescent
  val boundaries = buildList {
    add(lineStart)
    add(lineEnd)
    spans.forEach {
      add(text.getSpanStart(it).coerceIn(lineStart, lineEnd))
      add(text.getSpanEnd(it).coerceIn(lineStart, lineEnd))
    }
  }.distinct().sorted()
  val descents = mutableListOf<Float>()
  for ((start, end) in boundaries.zipWithNext()) {
    if (end <= start) continue
    val runPaint = TextPaint(paint)
    text.getSpans(start, end, MetricAffectingSpan::class.java).forEach { span ->
      val spanStart = text.getSpanStart(span)
      val spanEnd = text.getSpanEnd(span)
      if (spanStart <= start && spanEnd >= end) span.updateMeasureState(runPaint)
    }
    descents += runPaint.fontMetricsInt.descent.toFloat()
  }
  return nativeMonoFallbackDescent(baseDescent, descents)
}

/** Half-open overlap used by selection ownership and its boundary regression. */
internal fun selectionRangesOverlap(owned: IntRange, candidateStart: Int, candidateEndExclusive: Int): Boolean =
  candidateStart < owned.last + 1 && candidateEndExclusive > owned.first

internal data class NativeMonoVisualRun(val line: Int, val left: Float, val right: Float, val edge: String)

internal fun nativeMonoViewportRuns(
  text: CharSequence, marks: List<NativeMark>, layout: Layout, lines: IntRange,
): List<NativeMonoVisualRun> {
  val windowStart = layout.getLineStart(lines.first)
  val windowEnd = layout.getLineEnd(lines.last)
  return buildList {
    for (mark in marks) {
      val start = maxOf(mark.start, windowStart)
      val end = minOf(mark.end, windowEnd)
      if (start < end && mark.start >= 0 && mark.end <= text.length) {
        addAll(nativeMonoVisualRuns(text, start, end, layout, mark.edge))
      }
    }
  }
}

/**
 * Extract disjoint horizontal pieces of one saved mark on each visual line.
 * The selection path is generated by the same Layout used for glyphs and then
 * clipped to each line; no character-width approximation or bounding-box
 * bridge can invent a rule through whitespace or a bidi gap.
 */
internal fun nativeMonoVisualRuns(
  text: CharSequence,
  startOffset: Int,
  endOffsetExclusive: Int,
  layout: Layout,
  edge: String,
): List<NativeMonoVisualRun> {
  val start = startOffset.coerceIn(0, text.length)
  val end = endOffsetExclusive.coerceIn(0, text.length)
  if (end <= start || layout.lineCount <= 0) return emptyList()
  val firstLine = layout.getLineForOffset(start)
  val lastLine = layout.getLineForOffset((end - 1).coerceAtLeast(start))
  val result = mutableListOf<NativeMonoVisualRun>()
  for (line in firstLine..lastLine) {
    val lineStart = layout.getLineStart(line)
    // getLineVisibleEnd removes trailing whitespace and the explicit line
    // break. It prevents a selected newline from becoming a rule bridge.
    val visibleEnd = layout.getLineVisibleEnd(line).coerceAtMost(end)
    val segmentStart = maxOf(start, lineStart)
    val segmentEnd = visibleEnd
    if (segmentEnd <= segmentStart) continue

    val path = Path()
    layout.getSelectionPath(segmentStart, segmentEnd, path)
    val lineLeft = kotlin.math.floor(layout.getLineLeft(line).toDouble()).toInt() - 4
    val lineRight = kotlin.math.ceil(layout.getLineRight(line).toDouble()).toInt() + 4
    val lineTop = layout.getLineTop(line)
    val lineBottom = layout.getLineBottom(line).coerceAtLeast(lineTop + 1)
    if (lineRight <= lineLeft || lineBottom <= lineTop) continue
    val clipped = Region(lineLeft, lineTop, lineRight, lineBottom)
    val region = Region()
    if (!region.setPath(path, clipped) || region.isEmpty) continue
    val rects = mutableListOf<Rect>()
    val iterator = RegionIterator(region)
    val rect = Rect()
    while (iterator.next(rect)) {
      if (rect.right > rect.left && rect.bottom > lineTop && rect.top < lineBottom) rects += Rect(rect)
    }
    if (rects.isEmpty()) continue
    rects.sortBy { it.left }
    var left = rects.first().left
    var right = rects.first().right
    for (piece in rects.drop(1)) {
      // RegionIterator can split one rectangle into horizontal strips. Join
      // only touching strips; a real bidi gap remains an independent run.
      if (piece.left <= right + 1) right = maxOf(right, piece.right)
      else {
        result += NativeMonoVisualRun(line, left.toFloat(), right.toFloat(), edge)
        left = piece.left; right = piece.right
      }
    }
    result += NativeMonoVisualRun(line, left.toFloat(), right.toFloat(), edge)
  }
  return result
}

data class NativeMark(val id: String, val start: Int, val end: Int, val createdAt: Long, val background: Int, val foreground: Int, val edge: String = "none")
private class SavedBackground(color: Int) : BackgroundColorSpan(color)
private class SavedForeground(color: Int) : ForegroundColorSpan(color)

/** Android exposes ClickableSpan to accessibility services. All activations use the reader's link policy. */
private class ArticleLink(private val target: String, private val underline: Boolean) : ClickableSpan() {
  override fun onClick(widget: android.view.View) {
    (widget.parent as? NativeArticleView)?.activateLink(target)
  }
  override fun updateDrawState(paint: android.text.TextPaint) {
    paint.color = paint.linkColor
    if (underline) paint.isUnderlineText = true
  }
}

private fun Layout.inLine(offset: Int, within: Float): Int {
  val line = getLineForOffset(offset)
  return getLineTop(line) + ((getLineBottom(line) - getLineTop(line)) * within).toInt()
}

private fun Layout.pictureStart(line: Int): Int? = (text as? Spanned)?.let { all ->
  all.getSpans(getLineStart(line), getLineEnd(line), PictureSpan::class.java).firstOrNull()?.let(all::getSpanStart)?.takeIf { it >= getLineStart(line) }
}

/** Layout position of the new first line. [top] and the result count from the first line of the text. */
internal fun pageTurnTarget(layout: Layout, top: Int, height: Int, forward: Boolean): Int {
  if (forward) {
    val bottom = top + height
    var line = layout.getLineForVertical(bottom)
    if (layout.getLineBottom(line) > bottom) line--
    line = line.coerceAtLeast(0)
    // A line of text is repeated, so that the eye finds its place. A picture that was whole is not shown twice.
    val next = if (layout.getLineBottom(line) <= bottom && layout.pictureStart(line) != null) layout.getLineBottom(line) else layout.getLineTop(line)
    // A line taller than the screen: go on inside it.
    return if (next > top) next else top + height * 9 / 10
  }
  var first = layout.getLineForVertical(top.coerceAtLeast(0))
  if (layout.getLineTop(first) < top && first < layout.lineCount - 1) first++
  val wanted = (if (layout.pictureStart(first) != null && layout.getLineTop(first) >= top) layout.getLineTop(first) else layout.getLineBottom(first)) - height
  if (wanted <= 0) return -height
  var line = layout.getLineForVertical(wanted)
  if (layout.getLineTop(line) < wanted) line++
  val previous = layout.getLineTop(line)
  return if (previous < top) previous else top - height * 9 / 10
}

/** Build on Dispatchers.Default before assigning to the native surface. */
fun nativeArticleText(value: RenderedProjection, density: Float = 1f, pictures: PictureFrame? = null): SpannableString {
  val out = SpannableString(value.text)
  fun span(style: Any, start: Int, end: Int) {
    if (end > start) out.setSpan(style, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
  }
  value.styles.forEach {
    when (it.style) {
      TextStyle.BOLD -> span(StyleSpan(Typeface.BOLD), it.start, it.end)
      TextStyle.ITALIC -> span(StyleSpan(Typeface.ITALIC), it.start, it.end)
      TextStyle.STRIKE -> span(StrikethroughSpan(), it.start, it.end)
      TextStyle.CODE -> span(TypefaceSpan("monospace"), it.start, it.end)
      TextStyle.LINK -> it.value?.let { target -> span(ArticleLink(target, underline = true), it.start, it.end) }
      TextStyle.FOOTNOTE_REF -> {
        it.value?.let { target -> span(ArticleLink(target, underline = false), it.start, it.end) }
        span(RelativeSizeSpan(0.75f), it.start, it.end)
      }
    }
  }
  value.blocks.forEach {
    if (it.kind == TextKind.HEADING) {
      span(RelativeSizeSpan(if (it.level == 1) 1.45f else 1.2f), it.start, it.bodyEnd)
      span(StyleSpan(Typeface.BOLD), it.start, it.bodyEnd)
    }
    if (it.kind == TextKind.CODE || it.kind == TextKind.TABLE) span(TypefaceSpan("monospace"), it.start, it.end)
    if (it.depth > 0) span(LeadingMarginSpan.Standard((it.depth * 16 * density).toInt()), it.start, it.end)
  }
  if (pictures != null) value.pictures.forEach { out.addPicture(it, value, pictures, density) }
  return out
}

private fun PictureFrame.of(place: ProjectedPicture): ArticlePicture? = pictures[com.reader.app.nostr.Reader3.pictureKey(place.url)]

private fun Spannable.addPicture(place: ProjectedPicture, value: RenderedProjection, frame: PictureFrame, density: Float) {
  val picture = frame.of(place) ?: return
  if (place.end > place.start) setSpan(PictureSpan(picture, value.text.substring(place.start, place.end), frame, (place.depth * 16 * density).toInt()), place.start, place.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}


/** Pure ownership gate used by the native completion callback; no Android session identity assumptions. */
internal class PenSettlementPolicy {
  class Completion internal constructor(val session: String, val start: Int, val end: Int, internal val generation: Long)
  private var generation = 0L
  private var pending: Completion? = null
  private var saved: Completion? = null
  private var settledGeneration: Long? = null

  fun beginGesture() { generation++; saved = null }
  fun invalidate() { beginGesture(); pending = null; settledGeneration = null }

  fun ownsSavedRange(start: Int, end: Int): Boolean =
    saved?.let { it.start == start && it.end == end } == true

  fun settle(session: String, start: Int, end: Int): Completion? {
    if (settledGeneration == generation) return null
    settledGeneration = generation
    return Completion(session, start, end, generation).also { pending = it }
  }

  fun acknowledge(completion: Completion, success: Boolean, start: Int, end: Int, gestureActive: Boolean): Boolean {
    if (pending !== completion || completion.generation != generation) return false
    pending = null
    if (!success) { settledGeneration = null; return false }
    saved = completion
    return !gestureActive && ownsSavedRange(start, end)
  }
}
