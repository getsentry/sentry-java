@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // to access internal vals

package io.sentry.android.replay.viewhierarchy

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.isUnspecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.LayoutNode
import androidx.compose.ui.node.Owner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.TextUnit
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.SentryMaskingOptions
import io.sentry.android.replay.SentryReplayModifiers
import io.sentry.android.replay.util.ComposeTextLayout
import io.sentry.android.replay.util.SentryReplayDebug
import io.sentry.android.replay.util.boundsInWindow
import io.sentry.android.replay.util.findTextColor
import io.sentry.android.replay.util.isMaskableImage
import io.sentry.android.replay.util.toOpaque
import io.sentry.android.replay.util.toRect
import io.sentry.android.replay.viewhierarchy.ViewHierarchyNode.GenericViewHierarchyNode
import io.sentry.android.replay.viewhierarchy.ViewHierarchyNode.ImageViewHierarchyNode
import io.sentry.android.replay.viewhierarchy.ViewHierarchyNode.TextViewHierarchyNode
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.abs

@SuppressLint("UseRequiresApi")
@TargetApi(26)
internal object ComposeViewHierarchyNode {
  private val getCollapsedSemanticsMethod: Method? by
    lazy(LazyThreadSafetyMode.NONE) {
      try {
        return@lazy LayoutNode::class
          .java
          .getDeclaredMethod("getCollapsedSemantics\$ui_release")
          .apply { isAccessible = true }
      } catch (_: Throwable) {
        // ignore, as this method may not be available
      }
      return@lazy null
    }

  private var semanticsRetrievalErrorLogged: Boolean = false

  @JvmStatic
  internal fun retrieveSemanticsConfiguration(node: LayoutNode): SemanticsConfiguration? {
    return try {
      node.semanticsConfiguration
    } catch (t: Throwable) {
      // for backwards compatibility
      // Jetpack Compose 1.8 or older
      if (getCollapsedSemanticsMethod != null) {
        getCollapsedSemanticsMethod!!.invoke(node) as SemanticsConfiguration?
      } else {
        // re-throw t if there's no way to retrieve semantics
        throw t
      }
    }
  }

  /**
   * Since Compose doesn't have a concept of a View class (they are all composable functions), we
   * need to map the semantics node to a corresponding old view system class.
   */
  private fun getProxyClassName(isImage: Boolean, config: SemanticsConfiguration?): String =
    when {
      isImage -> SentryMaskingOptions.IMAGE_VIEW_CLASS_NAME
      config != null &&
        (config.contains(SemanticsProperties.Text) ||
          config.contains(SemanticsActions.SetText) ||
          config.contains(SemanticsProperties.EditableText)) ->
        SentryMaskingOptions.TEXT_VIEW_CLASS_NAME
      else -> "android.view.View"
    }

  private fun SemanticsConfiguration?.shouldMask(
    isImage: Boolean,
    options: SentryMaskingOptions,
  ): Boolean {
    val sentryPrivacyModifier = this?.getOrNull(SentryReplayModifiers.SentryPrivacy)
    if (sentryPrivacyModifier == "unmask") {
      options.trackCustomMasking()
      return false
    }

    if (sentryPrivacyModifier == "mask") {
      options.trackCustomMasking()
      return true
    }

    val className = getProxyClassName(isImage, this)
    if (options.unmaskViewClasses.contains(className)) {
      return false
    }

    return options.maskViewClasses.contains(className)
  }

  // Float errors (e.g. sin(180°) != 0) would otherwise mask the whole text, and rounding the line
  // rects outward already absorbs this much.
  private const val MAX_SKEW_PX = 0.5f

  private val UNMASKED_ORIGIN_AND_SCALE = Offset.Zero to Offset(1f, 1f)

  @Suppress("ktlint:standard:backing-property-naming")
  private var _rootCoordinates: WeakReference<LayoutCoordinates>? = null

  /**
   * Returns the unclipped window position of this layout's origin and the scale from its pixels to
   * window pixels, or null if it is rotated, as its content is then not axis-aligned in the window.
   * The layout must not be empty.
   */
  private fun LayoutCoordinates.originAndScaleInWindow(): Pair<Offset, Offset>? {
    val root = _rootCoordinates?.get() ?: findRootCoordinates()
    val width = size.width.toFloat()
    val height = size.height.toFloat()

    val origin = root.localToWindow(root.localPositionOf(this, Offset.Zero))
    val topRight = root.localToWindow(root.localPositionOf(this, Offset(width, 0f)))
    val bottomLeft = root.localToWindow(root.localPositionOf(this, Offset(0f, height)))
    // Compose has no public API for the accumulated rotation, so detect it from where the corners
    // land: an axis-aligned layout keeps its top edge horizontal and its left edge vertical.
    if (abs(topRight.y - origin.y) > MAX_SKEW_PX || abs(bottomLeft.x - origin.x) > MAX_SKEW_PX) {
      return null
    }
    return origin to Offset((topRight.x - origin.x) / width, (bottomLeft.y - origin.y) / height)
  }

  private fun fromComposeNode(
    node: LayoutNode,
    parent: ViewHierarchyNode?,
    distance: Int,
    isComposeRoot: Boolean,
    options: SentryMaskingOptions,
    logger: ILogger,
  ): ViewHierarchyNode? {
    val isInTree = node.isPlaced && node.isAttached
    if (!isInTree) {
      return null
    }

    if (isComposeRoot) {
      _rootCoordinates = WeakReference(node.coordinates.findRootCoordinates())
    }

    val visibleRect = node.coordinates.boundsInWindow(_rootCoordinates?.get())
    val semantics: SemanticsConfiguration?

    try {
      semantics = retrieveSemanticsConfiguration(node)
    } catch (t: Throwable) {
      if (!semanticsRetrievalErrorLogged) {
        semanticsRetrievalErrorLogged = true
        logger.log(
          SentryLevel.ERROR,
          t,
          """
          Error retrieving semantics information from Compose tree. Most likely you're using
          an unsupported version of androidx.compose.ui:ui. The supported
          version range is 1.5.0 - 1.10.2.
          If you're using a newer version, please open a github issue with the version
          you're using, so we can add support for it.
          """
            .trimIndent(),
        )
      }

      // fail fast in our own sample/UI-test apps (see SentryReplayDebug), so regressions surface
      // as crashes instead of silently degrading masking
      if (SentryReplayDebug.failFast) {
        throw t
      }

      // If we're unable to retrieve the semantics configuration
      // we should play safe and mask the whole node.
      return GenericViewHierarchyNode(
        x = visibleRect.left,
        y = visibleRect.top,
        width = node.width,
        height = node.height,
        elevation = (parent?.elevation ?: 0f),
        distance = distance,
        parent = parent,
        shouldMask = true,
        isImportantForContentCapture = false, // will be set by children
        isVisible =
          !SentryLayoutNodeHelper.isTransparent(node) &&
            visibleRect.height > 0 &&
            visibleRect.width > 0,
        visibleRect = visibleRect.toRect(),
      )
    }

    val isVisible =
      !SentryLayoutNodeHelper.isTransparent(node) &&
        (semantics == null || !semantics.contains(SemanticsProperties.InvisibleToUser)) &&
        visibleRect.height > 0 &&
        visibleRect.width > 0
    val isEditable =
      semantics?.contains(SemanticsActions.SetText) == true ||
        semantics?.contains(SemanticsProperties.EditableText) == true

    return when {
      semantics?.contains(SemanticsProperties.Text) == true || isEditable -> {
        val shouldMask = isVisible && semantics.shouldMask(isImage = false, options)

        parent?.setImportantForCaptureToAncestors(true)
        // TODO: if we get reports that it's slow, we can drop this, and just mask
        // TODO: the whole view instead of per-line
        val textLayoutResults = mutableListOf<TextLayoutResult>()
        semantics
          ?.getOrNull(SemanticsActions.GetTextLayoutResult)
          ?.action
          ?.invoke(textLayoutResults)

        val textLayoutResult = textLayoutResults.firstOrNull()
        var textColor = textLayoutResult?.layoutInput?.style?.color
        if (textColor?.isUnspecified == true) {
          textColor = node.findTextColor()
        }
        val isLaidOut = textLayoutResult?.layoutInput?.style?.fontSize != TextUnit.Unspecified
        // TODO: support editable text (currently there's a way to get @Composable's padding only
        // via reflection, and we can't reliably mask input fields based on TextLayout, so we mask
        // the whole view instead)
        val originAndScale =
          when {
            textLayoutResult == null || isEditable || !isLaidOut -> null
            // the position is only needed to draw masks, and is expensive to compute
            !shouldMask -> UNMASKED_ORIGIN_AND_SCALE
            // a rotated text has no per-line rects in the window, so it's masked as a whole
            else -> node.coordinates.originAndScaleInWindow()
          }
        TextViewHierarchyNode(
          layout =
            if (textLayoutResult != null && originAndScale != null) {
              ComposeTextLayout(textLayoutResult)
            } else {
              null
            },
          dominantColor = textColor?.toArgb()?.toOpaque(),
          layoutLeft = originAndScale?.first?.x ?: 0f,
          layoutTop = originAndScale?.first?.y ?: 0f,
          layoutScaleX = originAndScale?.second?.x ?: 1f,
          layoutScaleY = originAndScale?.second?.y ?: 1f,
          x = visibleRect.left,
          y = visibleRect.top,
          width = node.width,
          height = node.height,
          elevation = (parent?.elevation ?: 0f),
          distance = distance,
          parent = parent,
          shouldMask = shouldMask,
          isImportantForContentCapture = true,
          isVisible = isVisible,
          visibleRect = visibleRect.toRect(),
        )
      }
      else -> {
        val isMaskableImage = node.isMaskableImage()
        if (isMaskableImage != null) {
          val shouldMask = isVisible && semantics.shouldMask(isImage = true, options)

          parent?.setImportantForCaptureToAncestors(true)
          ImageViewHierarchyNode(
            x = visibleRect.left,
            y = visibleRect.top,
            width = node.width,
            height = node.height,
            elevation = (parent?.elevation ?: 0f),
            distance = distance,
            parent = parent,
            isVisible = isVisible,
            isImportantForContentCapture = true,
            shouldMask = shouldMask && isMaskableImage,
            visibleRect = visibleRect.toRect(),
          )
        } else {
          val shouldMask = isVisible && semantics.shouldMask(isImage = false, options)

          // TODO: this currently does not support embedded AndroidViews, we'd have to
          // TODO: traverse the ViewHierarchyNode here again. For now we can recommend
          // TODO: using custom modifiers to obscure the entire node if it's sensitive
          GenericViewHierarchyNode(
            x = visibleRect.left,
            y = visibleRect.top,
            width = node.width,
            height = node.height,
            elevation = (parent?.elevation ?: 0f),
            distance = distance,
            parent = parent,
            shouldMask = shouldMask,
            isImportantForContentCapture = false, // will be set by children
            isVisible = isVisible,
            visibleRect = visibleRect.toRect(),
          )
        }
      }
    }
  }

  fun fromView(
    view: View,
    parent: ViewHierarchyNode?,
    options: SentryMaskingOptions,
    logger: ILogger,
  ): Boolean {
    if (!view::class.java.name.contains("AndroidComposeView")) {
      return false
    }

    if (parent == null) {
      return false
    }

    try {
      val rootNode =
        (view as? Owner)?.root ?: error("${view::class.java.name} is not a Compose Owner")
      rootNode.traverse(parent, isComposeRoot = true, options, logger)
    } catch (e: Throwable) {
      logger.log(
        SentryLevel.ERROR,
        e,
        """
        Error traversing Compose tree. Most likely you're using an unsupported version of
        androidx.compose.ui:ui. The minimum supported version is 1.5.0. If it's a newer
        version, please open a github issue with the version you're using, so we can add
        support for it.
        """
          .trimIndent(),
      )
      // fail fast in our own sample/UI-test apps (see SentryReplayDebug), so regressions surface
      // as crashes instead of a fully masked Compose view
      if (SentryReplayDebug.failFast) {
        throw e
      }
      // We can't tell which parts of the Compose view are sensitive, so we mask all of it,
      // regardless of the masking options
      parent.children =
        listOf(
          GenericViewHierarchyNode(
            x = parent.x,
            y = parent.y,
            width = parent.width,
            height = parent.height,
            elevation = parent.elevation,
            distance = 0,
            parent = parent,
            shouldMask = true,
            isImportantForContentCapture = true,
            isVisible = parent.isVisible,
            visibleRect = parent.visibleRect,
          ),
        )
    }

    return true
  }

  private fun LayoutNode.traverse(
    parentNode: ViewHierarchyNode,
    isComposeRoot: Boolean,
    options: SentryMaskingOptions,
    logger: ILogger,
  ) {
    val children = SentryLayoutNodeHelper.getChildren(this)
    if (children.isEmpty()) {
      return
    }

    val childNodes = ArrayList<ViewHierarchyNode>(children.size)
    for (index in children.indices) {
      val child = children[index]
      val childNode = fromComposeNode(child, parentNode, index, isComposeRoot, options, logger)
      if (childNode != null) {
        childNodes.add(childNode)
        child.traverse(childNode, isComposeRoot = false, options, logger)
      }
    }
    parentNode.children = childNodes
  }
}
