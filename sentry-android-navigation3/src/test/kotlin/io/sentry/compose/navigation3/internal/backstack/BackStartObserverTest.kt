package io.sentry.compose.navigation3.internal.backstack

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.sentry.compose.navigation3.TestNavigationEventDispatcherOwner
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Tests for [ObserveBackStarts]. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class BackStartObserverTest {

  @get:Rule(order = 1)
  val addActivityToRobolectricRule =
    object : TestWatcher() {
      override fun starting(description: Description?) {
        super.starting(description)
        val appContext: Application = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(appContext.packageManager)
          .addActivityIfNotPresent(
            ComponentName(appContext.packageName, ComponentActivity::class.java.name),
          )
      }
    }

  @get:Rule(order = 2) val composeRule = createAndroidComposeRule<ComponentActivity>()

  private val home = "home"
  private val profile = "profile"
  private val settings = "settings"

  private val tracker = mock<BackStartTracker<String>>()
  private val dispatcherOwner = TestNavigationEventDispatcherOwner()

  @Test
  fun `reports a back start with the back stack when a back navigation starts`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))

    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()

    verify(tracker).onBackStarted(listOf(home, profile))
  }

  @Test
  fun `reports the back stack current when a back navigation starts`() {
    val backStack = mutableStateOf(listOf(home, profile))
    observeBackStarts(backStack)
    composeRule.runOnIdle { backStack.value = listOf(home, profile, settings) }
    composeRule.waitForIdle()

    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()

    verify(tracker).onBackStarted(listOf(home, profile, settings))
  }

  @Test
  fun `reports one back start while a back navigation progresses`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))

    composeRule.runOnIdle {
      dispatcherOwner.input.backStarted(NavigationEvent(progress = 0f))
      dispatcherOwner.input.backProgressed(NavigationEvent(progress = 0.5f))
    }
    composeRule.waitForIdle()

    verify(tracker, times(1)).onBackStarted(any())
    verify(tracker, never()).onBackSettled()
  }

  @Test
  fun `reports that the back navigation settled when it completes`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))
    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()

    composeRule.runOnIdle { dispatcherOwner.input.backCompleted() }
    composeRule.waitForIdle()

    verify(tracker).onBackSettled()
  }

  @Test
  fun `reports that the back navigation settled when it is cancelled`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))
    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()

    composeRule.runOnIdle { dispatcherOwner.input.backCancelled() }
    composeRule.waitForIdle()

    verify(tracker).onBackSettled()
  }

  @Test
  fun `reports a back start for each back navigation`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))
    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()
    composeRule.runOnIdle { dispatcherOwner.input.backCancelled() }
    composeRule.waitForIdle()

    composeRule.runOnIdle { dispatcherOwner.input.backStarted(NavigationEvent()) }
    composeRule.waitForIdle()

    verify(tracker, times(2)).onBackStarted(listOf(home, profile))
  }

  @Test
  fun `reports nothing for a forward navigation`() {
    observeBackStarts(mutableStateOf(listOf(home, profile)))

    composeRule.runOnIdle { dispatcherOwner.input.forwardStarted(NavigationEvent()) }
    composeRule.waitForIdle()
    composeRule.runOnIdle { dispatcherOwner.input.forwardCompleted() }
    composeRule.waitForIdle()

    verify(tracker, never()).onBackStarted(any())
    verify(tracker, never()).onBackSettled()
  }

  private fun observeBackStarts(backStack: State<List<String>>) {
    composeRule.setContent {
      CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides dispatcherOwner) {
        ObserveBackStarts(tracker, backStack)
      }
    }
    composeRule.waitForIdle()
  }
}
