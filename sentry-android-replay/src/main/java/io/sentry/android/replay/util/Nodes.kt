/*
 * Portions of this file are adapted from AndroidX Compose UI:
 *  - the `boundsInWindow` extension is a faster copy of `LayoutCoordinates.boundsInWindow`
 *  - the `fastMinOf`, `fastMaxOf`, `fastCoerceIn`, `fastCoerceAtLeast` and `fastCoerceAtMost`
 *    helpers are copied from `androidx.compose.ui.util.MathHelpers`
 *
 * Adapted from:
 * https://github.com/androidx/androidx/blob/fc7df0dd68466ac3bb16b1c79b7a73dd0bfdd4c1/compose/ui/ui/src/commonMain/kotlin/androidx/compose/ui/layout/LayoutCoordinates.kt
 * https://github.com/androidx/androidx/blob/androidx-main/compose/ui/ui-util/src/commonMain/kotlin/androidx/compose/ui/util/MathHelpers.kt
 *
 * Copyright (C) 2019, 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // to access internal vals and classes

package io.sentry.android.replay.util

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.painter.BrushPainter
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.LayoutNode
import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal class ComposeTextLayout(internal val layout: TextLayoutResult) : TextLayout {
  override val lineCount: Int
    get() = layout.lineCount

  override val dominantTextColor: Int?
    get() = null

  /**
   * The paragraph may be laid out with a wider width (constraint maxWidth) than the actual node
   * (layout result size). When that happens, getLineLeft/getLineRight return positions in the
   * paragraph coordinate system, which don't match the node's bounds. In that case, text alignment
   * has no visible effect, so we fall back to using line width starting from x=0.
   */
  private val paragraphWidthExceedsNode: Boolean
    get() = layout.multiParagraph.width > layout.size.width

  override fun getLineLeft(line: Int): Float {
    if (paragraphWidthExceedsNode) {
      return 0f
    }
    return layout.getLineLeft(line)
  }

  override fun getLineRight(line: Int): Float {
    if (paragraphWidthExceedsNode) {
      return layout.multiParagraph.getLineWidth(line)
    }
    return layout.getLineRight(line)
  }

  override fun getLineTop(line: Int): Int = layout.getLineTop(line).roundToInt()

  override fun getLineBottom(line: Int): Int = layout.getLineBottom(line).roundToInt()
}

// TODO: probably most of the below we can do via bytecode instrumentation and speed up at runtime

/**
 * This method is necessary to mask images in Compose.
 *
 * We heuristically look up for classes that have a [Painter] modifier, usually they all have a
 * `Painter` string in their name, e.g. PainterElement, PainterModifierNodeElement or
 * ContentPainterModifier for Coil.
 *
 * That's not going to cover all cases, but probably 90%.
 *
 * Returns null if the node has no such modifier, otherwise whether the image should be masked (see
 * [isMaskable]). If the modifier has no readable `painter` member, e.g. Coil 3.1+ keeps the painter
 * on its Modifier.Node instead, we can't tell what it draws, so we treat it as maskable. For Coil
 * that's the same result as reading it: its painter is always the `AsyncImagePainter` wrapper,
 * which [isMaskable] can't tell apart from a remote image.
 *
 * We also add special proguard rules to keep the `Painter` class names and their `painter` member.
 */
internal fun LayoutNode.isMaskableImage(): Boolean? {
  val modifierInfos = getModifierInfo()
  for (index in modifierInfos.indices) {
    val modifier = modifierInfos[index].modifier
    if (modifier::class.java.name.contains("Painter")) {
      // a lookup by name instead of getDeclaredField, which throws on every frame for Coil 3.1+
      val painter =
        modifier::class
          .java
          .declaredFields
          .firstOrNull { it.name == "painter" }
          ?.apply { isAccessible = true }
          ?.get(modifier) as? Painter
      return painter?.isMaskable() ?: true
    }
  }
  return null
}

/**
 * Only [VectorPainter], [ColorPainter], and [BrushPainter] are left unmasked, because they draw
 * local vectors and fills. Every other Painter may draw a remote image, so it is masked.
 *
 * In theory, [androidx.compose.ui.graphics.painter.BitmapPainter] can also come from local assets,
 * but it can as well come from a network resource, so we preemptively mask it.
 */
internal fun Painter.isMaskable(): Boolean =
  this !is VectorPainter && this !is ColorPainter && this !is BrushPainter

/**
 * This method is necessary to mask text in Compose.
 *
 * We heuristically look up for classes that have a [Text] modifier, usually they all have a `Text`
 * string in their name, e.g. TextStringSimpleElement or TextAnnotatedStringElement. We then get the
 * color from the modifier, to be able to mask it with the correct color.
 *
 * We also add special proguard rules to keep the `Text` class names and their `color` member.
 */
internal fun LayoutNode.findTextColor(): Color? {
  val modifierInfos = getModifierInfo()
  for (index in modifierInfos.indices) {
    val modifier = modifierInfos[index].modifier
    val modifierClassName = modifier::class.java.name
    if (modifierClassName.contains("Text")) {
      return try {
        (modifier::class.java.getDeclaredField("color").apply { isAccessible = true }.get(modifier)
            as? ColorProducer)
          ?.invoke()
      } catch (e: Throwable) {
        null
      }
    }
  }
  return null
}

/**
 * Returns the smaller of the given values. If any value is NaN, returns NaN. Preferred over
 * `kotlin.comparisons.minOf()` for 4 arguments as it avoids allocating an array because of the
 * varargs.
 */
private inline fun fastMinOf(a: Float, b: Float, c: Float, d: Float): Float =
  minOf(a, minOf(b, minOf(c, d)))

/**
 * Returns the largest of the given values. If any value is NaN, returns NaN. Preferred over
 * `kotlin.comparisons.maxOf()` for 4 arguments as it avoids allocating an array because of the
 * varargs.
 */
private inline fun fastMaxOf(a: Float, b: Float, c: Float, d: Float): Float =
  maxOf(a, maxOf(b, maxOf(c, d)))

/**
 * Returns this float value clamped in the inclusive range defined by [minimumValue] and
 * [maximumValue]. Unlike [Float.coerceIn], the range is not validated: the caller must ensure that
 * [minimumValue] is less than [maximumValue].
 */
private inline fun Float.fastCoerceIn(minimumValue: Float, maximumValue: Float) =
  this.fastCoerceAtLeast(minimumValue).fastCoerceAtMost(maximumValue)

/** Ensures that this value is not less than the specified [minimumValue]. */
private inline fun Float.fastCoerceAtLeast(minimumValue: Float): Float =
  if (this < minimumValue) minimumValue else this

/** Ensures that this value is not greater than the specified [maximumValue]. */
private inline fun Float.fastCoerceAtMost(maximumValue: Float): Float =
  if (this > maximumValue) maximumValue else this

/**
 * A faster copy of
 * https://github.com/androidx/androidx/blob/fc7df0dd68466ac3bb16b1c79b7a73dd0bfdd4c1/compose/ui/ui/src/commonMain/kotlin/androidx/compose/ui/layout/LayoutCoordinates.kt#L187
 *
 * Since we traverse the tree from the root, we don't need to find it again from the leaf node and
 * just pass it as an argument.
 *
 * @return boundaries of this layout relative to the window's origin.
 */
internal fun LayoutCoordinates.boundsInWindow(rootCoordinates: LayoutCoordinates?): Rect {
  val root = rootCoordinates ?: findRootCoordinates()

  val rootWidth = root.size.width.toFloat()
  val rootHeight = root.size.height.toFloat()

  // pass clipBounds explicitly to avoid the `localBoundingBoxOf$default` bridge that AGP 8.13's D8
  // desugars inconsistently on minSdk < 24
  val bounds = root.localBoundingBoxOf(this, true)
  val boundsLeft = bounds.left.fastCoerceIn(0f, rootWidth)
  val boundsTop = bounds.top.fastCoerceIn(0f, rootHeight)
  val boundsRight = bounds.right.fastCoerceIn(0f, rootWidth)
  val boundsBottom = bounds.bottom.fastCoerceIn(0f, rootHeight)

  if (boundsLeft == boundsRight || boundsTop == boundsBottom) {
    return Rect(0.0f, 0.0f, 0.0f, 0.0f)
  }

  val topLeft = root.localToWindow(Offset(boundsLeft, boundsTop))
  val topRight = root.localToWindow(Offset(boundsRight, boundsTop))
  val bottomRight = root.localToWindow(Offset(boundsRight, boundsBottom))
  val bottomLeft = root.localToWindow(Offset(boundsLeft, boundsBottom))

  val topLeftX = topLeft.x
  val topRightX = topRight.x
  val bottomLeftX = bottomLeft.x
  val bottomRightX = bottomRight.x

  val left = fastMinOf(topLeftX, topRightX, bottomLeftX, bottomRightX)
  val right = fastMaxOf(topLeftX, topRightX, bottomLeftX, bottomRightX)

  val topLeftY = topLeft.y
  val topRightY = topRight.y
  val bottomLeftY = bottomLeft.y
  val bottomRightY = bottomRight.y

  val top = fastMinOf(topLeftY, topRightY, bottomLeftY, bottomRightY)
  val bottom = fastMaxOf(topLeftY, topRightY, bottomLeftY, bottomRightY)

  return Rect(left, top, right, bottom)
}

/**
 * Returns the unclipped window position of this layout's origin and the scale from its pixels to
 * window pixels, or null if it is rotated, as its content is then not axis-aligned in the window.
 */
internal fun LayoutCoordinates.originAndScaleInWindow(
  rootCoordinates: LayoutCoordinates?,
): Pair<Offset, Offset>? {
  val root = rootCoordinates ?: findRootCoordinates()
  val width = size.width.toFloat()
  val height = size.height.toFloat()
  if (width <= 0f || height <= 0f) {
    return null
  }

  val origin = root.localToWindow(root.localPositionOf(this, Offset.Zero))
  val topRight = root.localToWindow(root.localPositionOf(this, Offset(width, 0f)))
  val bottomLeft = root.localToWindow(root.localPositionOf(this, Offset(0f, height)))
  // Compose has no public API for the accumulated rotation, so detect it from where the corners
  // land: an axis-aligned layout keeps its top edge horizontal and its left edge vertical. Allow
  // half a pixel of skew across the whole layout, as float errors (e.g. sin(180°) != 0) would
  // otherwise mask the whole text, and roundOut of the line rects already absorbs that much.
  if (abs(topRight.y - origin.y) > 0.5f || abs(bottomLeft.x - origin.x) > 0.5f) {
    return null
  }
  return origin to Offset((topRight.x - origin.x) / width, (bottomLeft.y - origin.y) / height)
}

internal fun Rect.toRect(): android.graphics.Rect {
  // Round outward (floor min edges, ceil max edges) so that a sub-pixel but non-empty Rect doesn't
  // collapse to a zero-width/height android.graphics.Rect. Otherwise a node could be marked visible
  // and maskable based on the float bounds, while the integer rect the MaskRenderer draws has zero
  // area, leaving sensitive content unmasked. Rounding outward also biases toward over-masking.
  return android.graphics.Rect(
    floor(left).toInt(),
    floor(top).toInt(),
    ceil(right).toInt(),
    ceil(bottom).toInt(),
  )
}
