package io.sentry.compose.navigation3.internal.lifecycle

/** The placement of a nav effect of this owner, which isn't in a dialog window by default. */
internal fun NavEffectOwner.toPlacement(isInDialogWindow: Boolean = false): NavEffectPlacement =
  NavEffectPlacement(owner = this, isInDialogWindow = isInDialogWindow)
