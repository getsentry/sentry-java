package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Covers the equality of placements, and [findOverlayRootView], which finds the overlay window of a
 * placement. Each placement in these tests has its own [NavEffectOwner] instance, as it does in
 * production.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class NavEffectPlacementTest {

  private val lifecycle = mock<Lifecycle>()
  private val otherLifecycle = mock<Lifecycle>()

  private val overlayRootView = mock<View>()
  private val otherOverlayRootView = mock<View>()

  // region equal placements

  @Test
  fun `placements outside overlay windows are equal if their owners have the same lifecycle`() {
    val placement = NavEffectPlacement(owner(lifecycle), overlayRootView = null)
    val other = NavEffectPlacement(owner(lifecycle), overlayRootView = null)

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  @Test
  fun `placements in the same overlay window are equal if their owners have the same lifecycle`() {
    val placement = NavEffectPlacement(owner(lifecycle), overlayRootView)
    val other = NavEffectPlacement(owner(lifecycle), overlayRootView)

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  @Test
  fun `placements are equal if their owners have the same lifecycle but different names and host activities`() {
    val placement =
      NavEffectPlacement(
        NavEffectOwner("HomeActivity", lifecycle, hostActivity = mock<Activity>()),
        overlayRootView,
      )
    val other =
      NavEffectPlacement(
        NavEffectOwner("Dialog", lifecycle, hostActivity = null),
        overlayRootView,
      )

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  // endregion

  // region unequal placements

  @Test
  fun `placements outside overlay windows aren't equal if their owners have different lifecycles`() {
    val placement = NavEffectPlacement(owner(lifecycle), overlayRootView = null)
    val other = NavEffectPlacement(owner(otherLifecycle), overlayRootView = null)

    assertThat(placement).isNotEqualTo(other)
  }

  @Test
  fun `placements in the same overlay window aren't equal if their owners have different lifecycles`() {
    val placement = NavEffectPlacement(owner(lifecycle), overlayRootView)
    val other = NavEffectPlacement(owner(otherLifecycle), overlayRootView)

    assertThat(placement).isNotEqualTo(other)
  }

  @Test
  fun `a placement in an overlay window isn't equal to one of the same owner outside overlay windows`() {
    val inOverlayWindow = NavEffectPlacement(owner(lifecycle), overlayRootView)
    val outsideOverlayWindows = NavEffectPlacement(owner(lifecycle), overlayRootView = null)

    assertThat(inOverlayWindow).isNotEqualTo(outsideOverlayWindows)
    assertThat(outsideOverlayWindows).isNotEqualTo(inOverlayWindow)
  }

  @Test
  fun `placements of the same owner in different overlay windows aren't equal`() {
    val placement = NavEffectPlacement(owner(lifecycle), overlayRootView)
    val other = NavEffectPlacement(owner(lifecycle), otherOverlayRootView)

    assertThat(placement).isNotEqualTo(other)
  }

  // endregion

  // region findOverlayRootView()

  @Test
  fun `findOverlayRootView() - returns null for a view in the activity's own window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val view = View(activity)
    activity.setContentView(FrameLayout(activity).apply { addView(view) })
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()

    assertThat(view.findOverlayRootView(activity)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns the root view of the dialog that displays the view`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val dialog = Dialog(activity)
    val view = viewInDialogShownBy(activity, dialog)

    assertThat(view.findOverlayRootView(activity)).isSameInstanceAs(dialog.window?.decorView)
  }

  @Test
  fun `findOverlayRootView() - returns null for a view that isn't attached to a window`() {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    assertThat(View(activity).findOverlayRootView(activity)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns null if the activity is unknown`() {
    val view = viewInDialogShownBy(Robolectric.buildActivity(Activity::class.java).setup().get())

    assertThat(view.findOverlayRootView(null)).isNull()
  }

  @Test
  fun `findOverlayRootView() - returns null while the activity has no decor view`() {
    val activity = Robolectric.buildActivity(Activity::class.java).get()
    val view = viewInDialogShownBy(Robolectric.buildActivity(Activity::class.java).setup().get())

    assertThat(view.findOverlayRootView(activity)).isNull()
  }

  // endregion

  /** A new [NavEffectOwner] instance that has [lifecycle]. */
  private fun owner(lifecycle: Lifecycle) =
    NavEffectOwner("HomeActivity", lifecycle, hostActivity = null)

  /** A view attached to the window of [dialog], which [activity] shows. */
  private fun viewInDialogShownBy(activity: Activity, dialog: Dialog = Dialog(activity)): View {
    val view = View(activity)
    dialog.apply {
      setContentView(view)
      show()
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(view.isAttachedToWindow).isTrue()
    return view
  }
}
