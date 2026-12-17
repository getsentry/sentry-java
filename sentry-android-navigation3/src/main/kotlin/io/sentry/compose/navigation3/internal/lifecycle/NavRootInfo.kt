package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.lifecycle.Lifecycle

/**
 * Describes the nav root of a `SentryNavEffect`.
 *
 * A "nav root" is the Activity or Fragment whose content calls a `SentryNavEffect` and owns the
 * back stack the effect observes.
 */
internal class NavRootInfo(
  /** The nav root's lifecycle. */
  val lifecycle: Lifecycle,
  /**
   * The Activity that displays the nav root's content, or `null` if it's unknown.
   *
   * If the nav root is itself an Activity, this is the nav root. If the nav root is a Fragment,
   * this is the Activity that hosts the Fragment.
   */
  val activity: Activity?,
  /**
   * Whether the nav root's content is in a window of its own above its host Activity's window, as a
   * `DialogFragment`'s content is.
   */
  val isInDialogWindow: Boolean = false,
  /**
   * A short name for the nav root in debug output, e.g., its class name, or `null` if it has none.
   *
   * A nav root without a name will be named after its kind: `Dialog` if it's hosted by a known
   * Activity and [in a dialog window][isInDialogWindow], `Fragment` if it's hosted by a known
   * Activity otherwise, and `NavRoot` if it's its Activity or its Activity is unknown.
   */
  val name: String? = null,
)

/**
 * Whether this attached view is in a window other than [activity]'s own, e.g., a dialog's. False
 * when either window is unknown.
 */
internal fun View.isInDialogWindowOf(activity: Activity?): Boolean {
  // peekDecorView() doesn't create the decor view as getDecorView() would.
  val activityDecorView = activity?.window?.peekDecorView() ?: return false
  return isAttachedToWindow && rootView !== activityDecorView
}

/**
 * The Activity the receiver belongs to, found by unwrapping [ContextWrapper]s (e.g., the
 * `ContextThemeWrapper` of a dialog), or `null` if there is none.
 */
internal fun Context.findActivity(): Activity? {
  var context: Context? = this
  while (context is ContextWrapper) {
    if (context is Activity) {
      return context
    }
    context = context.baseContext
  }
  return null
}
