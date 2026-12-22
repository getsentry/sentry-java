package androidx.compose.foundation

import androidx.compose.ui.Modifier

/**
 * Stub classes used by [io.sentry.compose.gestures.ComposeGestureTargetLocatorTest] so that Mockito
 * mocks of these classes return the correct [Class.getName] values at runtime.
 *
 * A stub replaces the Compose class of the same name in all of this module's unit tests. Don't stub
 * a class used by a composable that a test displays, such as `ClickableElement`: the composable
 * would crash.
 */
internal open class ScrollingLayoutElement : Modifier.Element

internal open class ScrollingContainerElement : Modifier.Element

internal open class ScrollableAreaElement : Modifier.Element
