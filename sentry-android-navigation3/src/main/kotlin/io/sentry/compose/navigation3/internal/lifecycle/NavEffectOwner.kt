package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/**
 * An Activity or Fragment whose content calls one or more `SentryNavEffect`s.
 *
 * (Note: If the host app or a library provides another `LocalLifecycleOwner` for that content, as
 * Navigation 2 does for each of its destinations, the owner will be the provided `LifecycleOwner`
 * instead.)
 *
 * A host app may have multiple nav effect owners, each of which may have one or more
 * `SentryNavEffect`s.
 */
internal class NavEffectOwner
@VisibleForTesting
internal constructor(
  /**
   * A short name for the owner, e.g., `HomeActivity`.
   *
   * Used by the [NavDecisionLog].
   */
  val name: String,
  /**
   * The owner's lifecycle.
   *
   * For a Fragment, this is the lifecycle of the Fragment's view. A Fragment can outlive its view,
   * e.g., while another Fragment replaces it, and this lifecycle is destroyed when the view is.
   *
   * If the host app or a library provides another `LocalLifecycleOwner` for the owner's content, as
   * Navigation 2 does for each of its destinations, this is the lifecycle of the provided
   * `LifecycleOwner`.
   */
  val lifecycle: Lifecycle,
  /**
   * The Activity that displays the owner's content, or `null` if it's unknown.
   *
   * If the owner is an Activity, this is the owner. If the owner is a Fragment, this is the
   * Activity that hosts the Fragment.
   */
  val hostActivity: Activity?,
) {

  /**
   * Whether the owner is the [hostActivity] itself, rather than, e.g., a Fragment in it.
   *
   * `false` if the [hostActivity] is unknown or isn't a `LifecycleOwner`.
   */
  val isHostActivity: Boolean
    get() = hostActivity?.owns(lifecycle) == true

  /**
   * Creates the info about the owner whose content has [lifecycleOwner], and derives the owner's
   * [name].
   *
   * @param lifecycleOwner The `LifecycleOwner` of the owner's content. For a Fragment, this is the
   *   `LifecycleOwner` of the Fragment's view.
   * @param isInDialogWindow Whether the nav effect that the info is created for is in a dialog
   *   window. Only used to derive the [name].
   */
  constructor(
    lifecycleOwner: LifecycleOwner,
    hostActivity: Activity?,
    isInDialogWindow: Boolean = false,
  ) : this(
    name = ownerName(lifecycleOwner, hostActivity, isInDialogWindow),
    lifecycle = lifecycleOwner.lifecycle,
    hostActivity = hostActivity,
  )
}

/** The [name][NavEffectOwner.name] derived for the owner whose content has [lifecycleOwner]. */
private fun ownerName(
  lifecycleOwner: LifecycleOwner,
  hostActivity: Activity?,
  isInDialogWindow: Boolean,
): String =
  when {
    hostActivity == null -> lifecycleOwner.debugName
    hostActivity.owns(lifecycleOwner.lifecycle) -> hostActivity.debugName
    // The LifecycleOwner of a Fragment's content is the Fragment's view LifecycleOwner, whose
    // class doesn't identify the Fragment.
    isInDialogWindow -> "Dialog"
    // Assumed to be a Fragment because we have no better intel and usually it will be. But
    // other non-Activity owners are possible, e.g., a Nav2 NavBackStackEntry. Loss of
    // fidelity is limited to the debug log and our golden tests.
    else -> "Fragment"
  }

/** Whether [lifecycle] is this Activity's own. False if this Activity isn't a `LifecycleOwner`. */
private fun Activity.owns(lifecycle: Lifecycle): Boolean =
  (this as? LifecycleOwner)?.lifecycle === lifecycle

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
