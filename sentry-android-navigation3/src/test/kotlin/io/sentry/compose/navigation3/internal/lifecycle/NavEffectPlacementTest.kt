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

  private val dialogRootView = mock<View>()
  private val otherDialogRootView = mock<View>()

  // region equal placements

  @Test
  fun `placements outside dialog windows are equal if their owners have the same lifecycle`() {
    val placement = NavEffectPlacement(owner(lifecycle), dialogRootView = null)
    val other = NavEffectPlacement(owner(lifecycle), dialogRootView = null)

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  @Test
  fun `placements in the same dialog window are equal if their owners have the same lifecycle`() {
    val placement = NavEffectPlacement(owner(lifecycle), dialogRootView)
    val other = NavEffectPlacement(owner(lifecycle), dialogRootView)

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  @Test
  fun `placements are equal if their owners have the same lifecycle but different names and host activities`() {
    val placement =
      NavEffectPlacement(
        NavEffectOwner("HomeActivity", lifecycle, hostActivity = mock<Activity>()),
        dialogRootView,
      )
    val other =
      NavEffectPlacement(
        NavEffectOwner("Dialog", lifecycle, hostActivity = null),
        dialogRootView,
      )

    assertThat(placement).isEqualTo(other)
    assertThat(placement.hashCode()).isEqualTo(other.hashCode())
  }

  // endregion

  // region unequal placements

  @Test
  fun `placements outside dialog windows aren't equal if their owners have different lifecycles`() {
    val placement = NavEffectPlacement(owner(lifecycle), dialogRootView = null)
    val other = NavEffectPlacement(owner(otherLifecycle), dialogRootView = null)

    assertThat(placement).isNotEqualTo(other)
  }

  @Test
  fun `placements in the same dialog window aren't equal if their owners have different lifecycles`() {
    val placement = NavEffectPlacement(owner(lifecycle), dialogRootView)
    val other = NavEffectPlacement(owner(otherLifecycle), dialogRootView)

    assertThat(placement).isNotEqualTo(other)
  }

  @Test
  fun `a placement in a dialog window isn't equal to one of the same owner outside dialog windows`() {
    val inDialogWindow = NavEffectPlacement(owner(lifecycle), dialogRootView)
    val outsideDialogWindows = NavEffectPlacement(owner(lifecycle), dialogRootView = null)

    assertThat(inDialogWindow).isNotEqualTo(outsideDialogWindows)
    assertThat(outsideDialogWindows).isNotEqualTo(inDialogWindow)
  }

  @Test
  fun `placements of the same owner in different dialog windows aren't equal`() {
    val placement = NavEffectPlacement(owner(lifecycle), dialogRootView)
    val other = NavEffectPlacement(owner(lifecycle), otherDialogRootView)

    assertThat(placement).isNotEqualTo(other)
  }

  // endregion

  /** A new [NavEffectOwner] instance that has [lifecycle]. */
  private fun owner(lifecycle: Lifecycle) =
    NavEffectOwner("HomeActivity", lifecycle, hostActivity = null)
}
