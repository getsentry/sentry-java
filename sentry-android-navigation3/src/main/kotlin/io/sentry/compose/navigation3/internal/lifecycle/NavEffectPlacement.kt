package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View

/**
 * The place in the host app where a `NavEffect` is displayed.
 *
 * Consists of an [owner] and, if the nav effect is in a dialog window, a [dialogRootView] that
 * distinguishes that window from the owner's other windows. Combined, those let us define what it
 * means for two nav effects to be in the same place.
 *
 * **Purpose and limitations**
 *
 * Placements help us select which of an app's nav effects may write its nav state to the Android
 * SDK's globally shared `IScope`, since only one may do so at a time. We want the selected effect
 * to be the one that contains the back stack entry with the user's current destination, and
 * tracking nav effect owners and windows helps us figure out which effect that is.
 *
 * Placement only gets us so far, however, as it's possible for multiple nav effects to share the
 * same placement (e.g., an Activity calls two nav effects from its own content). When that happens,
 * an additional mechanism for deciding which nav effect may write its state to the shared IScope is
 * needed (see `NavEffectFilter`).
 */
internal class NavEffectPlacement(
  /** The component whose content calls the nav effect. */
  val owner: NavEffectOwner,
  /**
   * The root View of the dialog window that displays the nav effect, or `null` if the nav effect
   * isn't known to be in a dialog window.
   *
   * **Disambiguates placements when owners have several windows**
   *
   * An Activity's content can be in several windows: the Activity's own, and one above it for each
   * open dialog, e.g., a `DialogFragment` or a Compose `Dialog`.
   *
   * An effect's [owner] is often enough to tell us which window the effect is in. For example, a
   * DialogFragment has its own window and is an owner in its own right. But that isn't the case for
   * Compose components that open their own windows, like `Dialog`, `Popup` or `ModalBottomSheet`.
   * Their nav effects have the same owner as the effects in the content beneath.
   *
   * This `dialogRootView` lets us treat nav effects in those `Dialog`, etc. windows as separate
   * placement. For example, if an Activity shows a `Dialog`, `dialogRootView` will be the
   * `Dialog`'s root View for a nav effect in the `Dialog`, but `null` for a nav effect in the
   * Activity's own window.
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
