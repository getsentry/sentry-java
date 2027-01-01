package io.sentry.compose.navigation3.internal.lifecycle

import android.view.View
import org.mockito.kotlin.mock

/**
 * The placement of a nav effect of this owner, which isn't in a dialog window by default. If
 * [isInDialogWindow] is `true`, the dialog window differs from that of every other placement.
 */
internal fun NavEffectOwner.toPlacement(isInDialogWindow: Boolean = false): NavEffectPlacement =
  NavEffectPlacement(owner = this, dialogRootView = if (isInDialogWindow) mock<View>() else null)
