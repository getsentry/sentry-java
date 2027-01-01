package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/**
 * A component whose content calls one or more `NavEffect`s.
 *
 * **Owner types**
 *
 * A nav effect owner is normally one of the following:
 *
 * 1. An Activity.
 * 2. A Fragment, including a DialogFragment, a Fragment in a ViewPager2, etc.
 * 3. A View-based dialog with its own lifecycle, i.e., a `ComponentDialog` or a subclass
 *    (`AppCompatDialog` or `BottomSheetDialog`).
 *
 * Note: Compose `Dialog`s aren't nav effect owners; instead, their nav effects belong to the
 * components that display the dialogs.
 *
 * In rare cases, a nav effect owner can be a `LifecycleOwner` other than those above, namely:
 *
 * - one that the host app has set on a View with `setViewTreeLifecycleOwner`; or
 * - the value of `LocalLifecycleOwner.current` at a `SentryNavEffect` call site, if the View tree
 *   that hosts the composition has no `LifecycleOwner`. (Nav effects added by the Sentry Android
 *   Gradle Plugin have no such fallback. They record nothing in this case.)
 *
 * **Nesting**
 *
 * A nav effect owner may contain other owners, and so may a component that isn't itself a nav
 * effect owner. The owner of a `NavEffect` is normally the innermost Activity, Fragment, or
 * View-based dialog whose content calls it.
 *
 * For example:
 * ```text
 * HomeActivity                     not an owner: calls no NavEffect itself
 * ├── ListFragment                 owner: calls NavEffect 1
 * ├── DetailFragment               owner: calls NavEffect 2
 * │   └── PickerDialogFragment     owner: calls NavEffect 3
 * └── SettingsFragment             not an owner
 *
 * ProductActivity                  owner: calls NavEffect 4
 * └── ViewPager2                   not an owner
 *     ├── Page1Fragment            owner: calls NavEffect 5
 *     └── Page2Fragment            not an owner
 * ```
 *
 * Note that ListFragment, DetailFragment, and PickerDialogFragment have the same [hostActivity],
 * viz., HomeActivity.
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
    // Assumed to be a Fragment, although a host app can also set another View tree owner. Loss of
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
