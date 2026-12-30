package io.sentry.android.replay.util

import android.graphics.Rect
import android.graphics.RectF

/**
 * An abstraction over [android.text.Layout] with different implementations for Views and Compose.
 */
internal interface TextLayout {
  val lineCount: Int

  /**
   * Returns the dominant text color of the layout by looking at the [ForegroundColorSpan] spans if
   * this text is a [Spanned] text. If the text is not a [Spanned] text or there are no spans, it
   * returns null.
   */
  val dominantTextColor: Int?

  fun getLineLeft(line: Int): Float

  fun getLineRight(line: Int): Float

  fun getLineTop(line: Int): Int

  fun getLineBottom(line: Int): Int
}

/**
 * Returns the window rects of the text lines that lie within [visibleRect].
 *
 * @param layoutLeft the unclipped window x of the layout's origin
 * @param layoutTop the unclipped window y of the layout's origin
 * @param layoutScaleX the horizontal scale from layout to window pixels
 * @param layoutScaleY the vertical scale from layout to window pixels
 */
internal fun TextLayout?.getVisibleRects(
  visibleRect: Rect,
  layoutLeft: Float,
  layoutTop: Float,
  layoutScaleX: Float,
  layoutScaleY: Float,
): List<Rect> {
  if (this == null) {
    return listOf(visibleRect)
  }

  val rects = mutableListOf<Rect>()
  val lineRect = RectF()
  for (i in 0 until lineCount) {
    lineRect.set(
      layoutLeft + layoutScaleX * getLineLeft(i),
      layoutTop + layoutScaleY * getLineTop(i),
      layoutLeft + layoutScaleX * getLineRight(i),
      layoutTop + layoutScaleY * getLineBottom(i),
    )
    // a negative scale mirrors the line
    lineRect.sort()
    val rect = Rect()
    lineRect.roundOut(rect)
    // a line that is scrolled or clipped out of view is not drawn
    if (rect.intersect(visibleRect)) {
      rects += rect
    }
  }
  return rects
}
