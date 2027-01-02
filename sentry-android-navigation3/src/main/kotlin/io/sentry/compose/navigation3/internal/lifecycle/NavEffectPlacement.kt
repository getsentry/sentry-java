package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View

/**
 * The place in the host app where a `NavEffect` is displayed: a window, and the component whose
 * content calls the nav effect there.
 *
 * Two placements are equal if their [owners][owner] have the same lifecycle, and their
 * [dialogRootView]s are the same instance or both `null`. Several nav effects can have equal
 * placements, e.g., if an Activity calls two nav effects from its own content.
 */
internal class NavEffectPlacement(
  /** The component whose content calls the nav effect. */
  val owner: NavEffectOwner,
  /**
   * The root View of the dialog window that displays the nav effect, or `null` if the nav effect
   * isn't known to be in a dialog window.
   *
   * A dialog window is a window above that of the [owner]'s [host
   * Activity][NavEffectOwner.hostActivity], e.g., the window of a Compose `Dialog` or a
   * `DialogFragment`. Each dialog window has its own root View, so nav effects are in the same
   * dialog window only if their root Views are the same instance.
   *
   * This isn't a property of the [owner], because nav effects in different windows can have the
   * same owner. For example, the nav effects in a Compose `Dialog` have the same owner as those in
   * the content beneath, which may itself be in a dialog window.
   */
  val dialogRootView: View?,
) {

  /** Whether the nav effect is in a dialog window. */
  val isInDialogWindow: Boolean
    get() = dialogRootView != null

  // Compare the owners' lifecycles rather than the owners, because each nav effect is given its own
  // NavEffectOwner instance, even if it has the same owner as another nav effect.
  override fun equals(other: Any?): Boolean =
    other is NavEffectPlacement &&
      owner.lifecycle === other.owner.lifecycle &&
      dialogRootView === other.dialogRootView

  override fun hashCode(): Int =
    31 * System.identityHashCode(owner.lifecycle) + System.identityHashCode(dialogRootView)
}

/**
 * The root View of the receiver's window if that window isn't [activity]'s own, e.g., if it's a
 * dialog's. `null` if the window is [activity]'s own, or if either window is unknown.
 */
internal fun View.findDialogRootView(activity: Activity?): View? {
  // peekDecorView() doesn't create the decor view as getDecorView() would.
  val activityDecorView = activity?.window?.peekDecorView() ?: return null
  return rootView.takeIf { isAttachedToWindow && it !== activityDecorView }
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
