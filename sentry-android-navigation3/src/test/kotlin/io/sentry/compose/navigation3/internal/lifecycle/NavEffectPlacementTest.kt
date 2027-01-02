package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.view.View
import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Covers the equality of placements. Each placement in these tests has its own [NavEffectOwner]
 * instance, as it does in production.
 */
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

  /** A new [NavEffectOwner] instance that has [lifecycle]. */
  private fun owner(lifecycle: Lifecycle) =
    NavEffectOwner("HomeActivity", lifecycle, hostActivity = null)
}
