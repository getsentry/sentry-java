package io.sentry.compose.navigation3.internal.lifecycle

import android.view.View
import org.mockito.kotlin.mock

/**
 * The placement of a nav effect of this owner, which isn't in an overlay window by default. If
 * [isInOverlayWindow] is `true`, the overlay window differs from that of every other placement.
 */
internal fun NavEffectOwner.toPlacement(isInOverlayWindow: Boolean = false): NavEffectPlacement =
  NavEffectPlacement(owner = this, overlayRootView = if (isInOverlayWindow) mock<View>() else null)
