package io.sentry.samples.android.navigation.nav3

import android.app.Activity
import android.content.res.Resources
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.sentry.compose.SentryModifier
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Records taps and scrolls in an Activity's window for the session log, independently of the SDK's
 * user interaction options.
 *
 * The target is named the way the SDK names it in `ui.action.*` transactions: a Compose node's test
 * tag, or a View's resource id. Like the SDK, it only sees the Activity's own window, not dialogs
 * or popups.
 */
internal class GestureRecordingWindowCallback(
  private val activity: Activity,
  private val delegate: Window.Callback,
) : Window.Callback by delegate {

  private val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
  private var downX = 0f
  private var downY = 0f
  private var moved = false

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = event.x
        downY = event.y
        moved = false
      }
      MotionEvent.ACTION_MOVE ->
        if (!moved && hypot(event.x - downX, event.y - downY) > touchSlop) {
          moved = true
        }
      // Resolved before dispatch, so the target is what was on screen when the finger lifted.
      MotionEvent.ACTION_UP -> recordGesture(event)
    }
    return delegate.dispatchTouchEvent(event)
  }

  private fun recordGesture(event: MotionEvent) {
    val root = activity.window?.decorView ?: return
    val gesture = if (moved) "scroll" else "click"
    val target = findTarget(root, downX, downY, scroll = moved)
    val subject = target?.name ?: "<no ${if (moved) "scrollable" else "clickable"} target>"
    val details =
      listOfNotNull(
          target?.text?.let { "\"$it\"" },
          if (moved) "direction=${direction(event.x - downX, event.y - downY)}" else null,
          "in ${activity.javaClass.simpleName}",
        )
        .joinToString(" ")
    NavigationSessionLog.record(
      SessionEventKind.INTERACTION,
      subject = subject,
      text = "$gesture $subject $details",
    )
  }

  private fun direction(dx: Float, dy: Float): String =
    if (abs(dx) > abs(dy)) {
      if (dx > 0) "right" else "left"
    } else {
      if (dy > 0) "down" else "up"
    }
}

private class GestureTarget(val name: String, val text: String?)

private fun findTarget(root: View, x: Float, y: Float, scroll: Boolean): GestureTarget? {
  val composeRoots = mutableListOf<ViewRootForTest>()
  collectComposeRoots(root, composeRoots)
  // Later roots are drawn above earlier ones.
  composeRoots.asReversed().forEach { composeRoot ->
    val node =
      findSemanticsTarget(
        composeRoot.semanticsOwner.unmergedRootSemanticsNode,
        Offset(x, y),
        inheritedTag = null,
        scroll = scroll,
      )
    if (node != null) return node
  }
  return findViewTarget(root, x, y, scroll)
}

private fun collectComposeRoots(view: View, out: MutableList<ViewRootForTest>) {
  if (!view.isShown) return
  if (view is ViewRootForTest) {
    out += view
    return
  }
  if (view is ViewGroup) {
    for (index in 0 until view.childCount) collectComposeRoots(view.getChildAt(index), out)
  }
}

private fun findSemanticsTarget(
  node: SemanticsNode,
  position: Offset,
  inheritedTag: String?,
  scroll: Boolean,
): GestureTarget? {
  if (!node.boundsInWindow.contains(position)) return null
  // The SDK names a target by its Sentry tag before its test tag.
  val tag =
    node.config.firstOrNull { (key, _) -> key.name == SentryModifier.TAG }?.value as? String
      ?: node.config.getOrNull(SemanticsProperties.TestTag)
      ?: inheritedTag
  node.children.asReversed().forEach { child ->
    findSemanticsTarget(child, position, tag, scroll)?.let {
      return it
    }
  }
  val isTarget =
    if (scroll) {
      node.config.getOrNull(SemanticsActions.ScrollBy) != null
    } else {
      node.config.getOrNull(SemanticsActions.OnClick) != null
    }
  if (!isTarget) return null
  return GestureTarget(name = tag ?: "<untagged composable>", text = node.firstText())
}

private fun SemanticsNode.firstText(): String? =
  config.getOrNull(SemanticsProperties.Text)?.joinToString(" ")?.takeIf { it.isNotBlank() }
    ?: children.firstNotNullOfOrNull { it.firstText() }

private fun findViewTarget(view: View, x: Float, y: Float, scroll: Boolean): GestureTarget? {
  if (!view.isShown || !view.containsWindowPoint(x, y)) return null
  if (view is ViewGroup) {
    for (index in view.childCount - 1 downTo 0) {
      findViewTarget(view.getChildAt(index), x, y, scroll)?.let {
        return it
      }
    }
  }
  val isTarget =
    if (scroll) {
      view.canScrollVertically(1) ||
        view.canScrollVertically(-1) ||
        view.canScrollHorizontally(1) ||
        view.canScrollHorizontally(-1)
    } else {
      view.isClickable
    }
  if (!isTarget) return null
  val name =
    if (view.id != View.NO_ID) {
      try {
        view.resources.getResourceEntryName(view.id)
      } catch (e: Resources.NotFoundException) {
        // Ids generated with View.generateViewId() have no resource name.
        null
      }
    } else {
      null
    }
  return GestureTarget(name = name ?: view.javaClass.simpleName, text = null)
}

private fun View.containsWindowPoint(x: Float, y: Float): Boolean {
  val location = IntArray(2)
  getLocationInWindow(location)
  return x >= location[0] && x < location[0] + width && y >= location[1] && y < location[1] + height
}
