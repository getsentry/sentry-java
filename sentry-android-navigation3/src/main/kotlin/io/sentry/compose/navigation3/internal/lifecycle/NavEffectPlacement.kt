package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View

/** The place in the host app where a `NavEffect` is displayed. */
internal class NavEffectPlacement(
  /** The component whose content calls the nav effect. */
  val owner: NavEffectOwner,
  /**
   * Whether the nav effect is in a window of its own, above the window of the [owner]'s [host
   * Activity][NavEffectOwner.hostActivity], as the content of a Compose `Dialog` or a
   * `DialogFragment` is.
   *
   * This isn't a property of the [owner], because nav effects inside and outside a Compose `Dialog`
   * can have the same owner.
   */
  val isInDialogWindow: Boolean,
)

/**
 * Whether the receiver is in a window other than [activity]'s own, e.g., a dialog's. False when
 * either window is unknown.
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
