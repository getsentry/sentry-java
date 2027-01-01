package io.sentry.compose.navigation3.internal

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Checks what's recorded for an Activity whose content has several nav effects, as Compose composes
 * and disposes them. `OwnerNavEffectsTest` covers the rules that choose between the nav effects.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SeveralNavEffectsIntegrationTest {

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

  @Serializable @SerialName("home") private data object Home

  @Serializable @SerialName("detail") private data object Detail

  @Serializable @SerialName("login") private data object Login

  @Serializable @SerialName("picker") private data object Picker

  private val recording = NavRecording()

  private val customMapper =
    BackStackEntryMapper<Any> { SentryBackStackEntry("custom-${it.toString().lowercase()}") }

  // region a manual nav effect and a NavDisplay for one back stack

  @Test
  fun `a manual nav effect before a NavDisplay records each navigation once, with its own mapper`() {
    val backStack = mutableStateListOf<Any>(Home)
    composeRule.setContent {
      recording.ManualNavEffect(backStack, customMapper)
      recording.InstrumentedNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens)
      .containsExactly("/custom-home", "/custom-detail")
      .inOrder()
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/custom-home", "/custom-detail")
      .inOrder()
  }

  @Test
  fun `a manual nav effect in a subcomposition takes over without recording the first screen again`() {
    val backStack = mutableStateListOf<Any>(Home)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(backStack)
      Subcomposed { recording.ManualNavEffect(backStack, customMapper) }
    }
    composeRule.waitForIdle()
    val firstTransaction = recording.transactions.single()
    val wasFirstTransactionFinished = firstTransaction.isFinished

    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()

    assertThat(wasFirstTransactionFinished).isFalse()
    assertThat(recording.recordedScreens).containsExactly("/home", "/custom-detail").inOrder()
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/home", "/custom-detail")
      .inOrder()
  }

  @Test
  fun `a NavDisplay records later navigation after the manual nav effect beside it leaves`() {
    val backStack = mutableStateListOf<Any>(Home)
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        recording.ManualNavEffect(backStack)
      }
      recording.InstrumentedNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isManualShown.value = false }
    composeRule.waitForIdle()
    val screensAfterHandover = recording.recordedScreens
    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()

    assertThat(screensAfterHandover).containsExactly("/home")
    assertThat(recording.recordedScreens).containsExactly("/home", "/detail").inOrder()
    assertThat(recording.transactions).hasSize(2)
  }

  @Test
  fun `changing a manual nav effect's options beside a NavDisplay keeps the current screen's record`() {
    val backStack = mutableStateListOf<Any>(Home)
    val options = mutableStateOf(SentryNavOptions())
    composeRule.setContent {
      recording.ManualNavEffect(backStack, customMapper, options.value)
      recording.InstrumentedNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle {
      options.value = SentryNavOptions { enableNavigationBreadcrumbs = false }
    }
    composeRule.waitForIdle()
    val transactionAfterChange = recording.scope.transaction
    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()

    assertThat(transactionAfterChange).isSameInstanceAs(recording.transactions.first())
    assertThat(recording.recordedScreens).containsExactly("/custom-home")
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/custom-home", "/custom-detail")
      .inOrder()
  }

  @Test
  fun `navigating in the frame that changes a manual nav effect's options records the navigation once`() {
    val backStack = mutableStateListOf<Any>(Home)
    val options = mutableStateOf(SentryNavOptions())
    composeRule.setContent {
      recording.ManualNavEffect(backStack, customMapper, options.value)
      recording.InstrumentedNavDisplay(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle {
      options.value = SentryNavOptions { maxCapturedBackStackEntries = 1 }
      backStack += Detail
    }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens)
      .containsExactly("/custom-home", "/custom-detail")
      .inOrder()
    assertThat(recording.transactions).hasSize(2)
  }

  // endregion

  // region several manual nav effects

  @Test
  fun `only the last of two manual nav effects in an Activity records navigation`() {
    val firstBackStack = mutableStateListOf<Any>(Home)
    val lastBackStack = mutableStateListOf<Any>(Picker)
    composeRule.setContent {
      recording.ManualNavEffect(firstBackStack)
      recording.ManualNavEffect(lastBackStack)
    }
    composeRule.waitForIdle()
    val screenBefore = recording.scope.screen
    val screensBefore = recording.recordedScreens

    composeRule.runOnIdle { firstBackStack += Login }
    composeRule.waitForIdle()
    composeRule.runOnIdle { lastBackStack += Detail }
    composeRule.waitForIdle()

    assertThat(screenBefore).isEqualTo("/picker")
    assertThat(recording.recordedScreens).isEqualTo(screensBefore + "/detail")
    assertThat(recording.scope.screen).isEqualTo("/detail")
  }

  @Test
  fun `a manual nav effect records its latest screen after a newer one beside it leaves`() {
    val backStack = mutableStateListOf<Any>(Home)
    val isNewerShown = mutableStateOf(false)
    composeRule.setContent {
      recording.ManualNavEffect(backStack)
      if (isNewerShown.value) {
        recording.ManualNavEffect(listOf(Picker))
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isNewerShown.value = true }
    composeRule.waitForIdle()
    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()
    val screenBesideNewer = recording.scope.screen
    composeRule.runOnIdle { isNewerShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenBesideNewer).isEqualTo("/picker")
    assertThat(recording.recordedScreens).containsExactly("/home", "/picker", "/detail").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/detail")
    assertThat(recording.scope.transaction?.name).isEqualTo("/detail")
  }

  @Test
  fun `changing the options of the older of two manual nav effects keeps the newer one's record`() {
    val olderBackStack = mutableStateListOf<Any>(Home)
    val newerBackStack = mutableStateListOf<Any>(Picker)
    val olderOptions = mutableStateOf(SentryNavOptions())
    composeRule.setContent {
      recording.ManualNavEffect(olderBackStack, options = olderOptions.value)
      recording.ManualNavEffect(newerBackStack)
    }
    composeRule.waitForIdle()
    val screensBefore = recording.recordedScreens
    val pickerTransaction = recording.scope.transaction

    composeRule.runOnIdle {
      olderOptions.value = SentryNavOptions { maxCapturedBackStackEntries = 1 }
    }
    composeRule.waitForIdle()
    val screenAfterChange = recording.scope.screen
    val transactionAfterChange = recording.scope.transaction
    composeRule.runOnIdle { olderBackStack += Login }
    composeRule.waitForIdle()
    composeRule.runOnIdle { newerBackStack += Detail }
    composeRule.waitForIdle()

    assertThat(screenAfterChange).isEqualTo("/picker")
    assertThat(pickerTransaction?.name).isEqualTo("/picker")
    assertThat(transactionAfterChange).isSameInstanceAs(pickerTransaction)
    assertThat(recording.recordedScreens).isEqualTo(screensBefore + "/detail")
    assertThat(recording.scope.screen).isEqualTo("/detail")
  }

  @Test
  fun `the older of two manual nav effects records with its changed options once the newer one leaves`() {
    val olderOptions = mutableStateOf(SentryNavOptions())
    val isNewerShown = mutableStateOf(true)
    composeRule.setContent {
      recording.ManualNavEffect(listOf(Home), options = olderOptions.value)
      if (isNewerShown.value) {
        recording.ManualNavEffect(listOf(Picker))
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle {
      olderOptions.value = SentryNavOptions { enableNavigationTransactions = false }
    }
    composeRule.waitForIdle()
    val screenBesideNewer = recording.scope.screen
    composeRule.runOnIdle { isNewerShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenBesideNewer).isEqualTo("/picker")
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isNull()
  }

  @Test
  fun `changing the options of the newer of two manual nav effects keeps its record`() {
    val olderBackStack = mutableStateListOf<Any>(Home)
    val newerBackStack = mutableStateListOf<Any>(Picker)
    val newerOptions = mutableStateOf(SentryNavOptions())
    composeRule.setContent {
      recording.ManualNavEffect(olderBackStack)
      recording.ManualNavEffect(newerBackStack, options = newerOptions.value)
    }
    composeRule.waitForIdle()
    val screensBefore = recording.recordedScreens
    val pickerTransaction = recording.scope.transaction

    composeRule.runOnIdle {
      newerOptions.value = SentryNavOptions { maxCapturedBackStackEntries = 1 }
    }
    composeRule.waitForIdle()
    val screenAfterChange = recording.scope.screen
    val transactionAfterChange = recording.scope.transaction
    composeRule.runOnIdle { olderBackStack += Login }
    composeRule.waitForIdle()
    composeRule.runOnIdle { newerBackStack += Detail }
    composeRule.waitForIdle()

    assertThat(screenAfterChange).isEqualTo("/picker")
    assertThat(pickerTransaction?.name).isEqualTo("/picker")
    assertThat(transactionAfterChange).isSameInstanceAs(pickerTransaction)
    assertThat(recording.recordedScreens).isEqualTo(screensBefore + "/detail")
  }

  @Test
  fun `changing the options of two manual nav effects in one frame keeps the newer one's record`() {
    val olderBackStack = mutableStateListOf<Any>(Home)
    val newerBackStack = mutableStateListOf<Any>(Picker)
    val options = mutableStateOf(SentryNavOptions())
    composeRule.setContent {
      recording.ManualNavEffect(olderBackStack, options = options.value)
      recording.ManualNavEffect(newerBackStack, options = options.value)
    }
    composeRule.waitForIdle()
    val screensBefore = recording.recordedScreens
    val pickerTransaction = recording.scope.transaction

    composeRule.runOnIdle { options.value = SentryNavOptions { maxCapturedBackStackEntries = 1 } }
    composeRule.waitForIdle()
    val screenAfterChange = recording.scope.screen
    val transactionAfterChange = recording.scope.transaction
    composeRule.runOnIdle { olderBackStack += Login }
    composeRule.waitForIdle()
    composeRule.runOnIdle { newerBackStack += Detail }
    composeRule.waitForIdle()

    assertThat(screenAfterChange).isEqualTo("/picker")
    assertThat(pickerTransaction?.name).isEqualTo("/picker")
    assertThat(transactionAfterChange).isSameInstanceAs(pickerTransaction)
    assertThat(recording.recordedScreens).isEqualTo(screensBefore + "/detail")
  }

  // endregion

  // region animations between nav effects

  @Test
  fun `a manual nav effect that fades in records its screen while the previous one is fading out`() {
    val fade = LoginToHomeFade(recording)
    composeRule.setContent { fade.Content { backStack -> recording.ManualNavEffect(backStack) } }
    composeRule.waitForIdle()

    composeRule.mainClock.autoAdvance = false
    composeRule.runOnIdle { fade.isLoggedIn.value = true }
    composeRule.waitForIdle()
    composeRule.mainClock.advanceTimeBy(FADE_MILLIS / 2L)
    composeRule.waitForIdle()
    val composedMidway = fade.composedScreens.toList()
    val recordedMidway = recording.recordedScreens
    val screenMidway = recording.scope.screen
    composeRule.mainClock.autoAdvance = true
    composeRule.waitForIdle()

    assertThat(composedMidway).containsExactly(Login, Home)
    assertThat(recordedMidway).containsExactly("/login", "/home").inOrder()
    assertThat(screenMidway).isEqualTo("/home")
    assertThat(fade.transactionsAtLaunch).containsExactly(Login, "/login", Home, "/home")

    assertThat(fade.composedScreens).containsExactly(Home)
    assertThat(recording.recordedScreens).isEqualTo(recordedMidway)
    assertThat(recording.transactions.map { it.name }).containsExactly("/login", "/home").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isSameInstanceAs(recording.transactions.last())
  }

  @Test
  fun `a NavDisplay that fades in records its screen while the previous one is fading out`() {
    val fade = LoginToHomeFade(recording)
    composeRule.setContent {
      fade.Content { backStack -> recording.InstrumentedNavDisplay(backStack) }
    }
    composeRule.waitForIdle()

    composeRule.mainClock.autoAdvance = false
    composeRule.runOnIdle { fade.isLoggedIn.value = true }
    composeRule.waitForIdle()
    composeRule.mainClock.advanceTimeBy(FADE_MILLIS / 2L)
    composeRule.waitForIdle()
    val composedMidway = fade.composedScreens.toList()
    val recordedMidway = recording.recordedScreens
    val screenMidway = recording.scope.screen
    composeRule.mainClock.autoAdvance = true
    composeRule.waitForIdle()

    assertThat(composedMidway).containsExactly(Login, Home)
    assertThat(recordedMidway).containsExactly("/login", "/home").inOrder()
    assertThat(screenMidway).isEqualTo("/home")
    assertThat(fade.transactionsAtLaunch).containsExactly(Login, "/login", Home, "/home")

    assertThat(fade.composedScreens).containsExactly(Home)
    assertThat(recording.recordedScreens).isEqualTo(recordedMidway)
    assertThat(recording.transactions.map { it.name }).containsExactly("/login", "/home").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isSameInstanceAs(recording.transactions.last())
  }

  // endregion

  // region Dialogs

  @Test
  fun `a manual nav effect in a Dialog records until the Dialog closes, then the one beneath is restored`() {
    val isDialogShown = mutableStateOf(false)
    composeRule.setContent {
      recording.ManualNavEffect(listOf(Home))
      if (isDialogShown.value) {
        Dialog(onDismissRequest = {}) { recording.ManualNavEffect(listOf(Picker)) }
      }
    }
    composeRule.waitForIdle()
    val homeTransaction = recording.transactions.single()

    composeRule.runOnIdle { isDialogShown.value = true }
    composeRule.waitForIdle()
    val screenInDialog = recording.scope.screen
    composeRule.runOnIdle { isDialogShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenInDialog).isEqualTo("/picker")
    assertThat(recording.recordedScreens).containsExactly("/home", "/picker").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isSameInstanceAs(homeTransaction)
  }

  @Test
  fun `a manual nav effect in a Dialog records until the Dialog closes, then the NavDisplay beneath is restored`() {
    val isDialogShown = mutableStateOf(false)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home))
      if (isDialogShown.value) {
        Dialog(onDismissRequest = {}) { recording.ManualNavEffect(listOf(Picker)) }
      }
    }
    composeRule.waitForIdle()
    val homeTransaction = recording.transactions.single()

    composeRule.runOnIdle { isDialogShown.value = true }
    composeRule.waitForIdle()
    val screenInDialog = recording.scope.screen
    composeRule.runOnIdle { isDialogShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenInDialog).isEqualTo("/picker")
    assertThat(recording.recordedScreens).containsExactly("/home", "/picker").inOrder()
    assertThat(recording.transactions.map { it.name }).containsExactly("/home", "/picker").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isSameInstanceAs(homeTransaction)
    assertThat(homeTransaction.isFinished).isFalse()
  }

  @Test
  fun `a NavDisplay in a Dialog records until the Dialog closes, then the NavDisplay beneath is restored`() {
    val isDialogShown = mutableStateOf(false)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home))
      if (isDialogShown.value) {
        Dialog(onDismissRequest = {}) { recording.InstrumentedNavDisplay(listOf(Picker)) }
      }
    }
    composeRule.waitForIdle()
    val homeTransaction = recording.transactions.single()

    composeRule.runOnIdle { isDialogShown.value = true }
    composeRule.waitForIdle()
    val screenInDialog = recording.scope.screen
    val transactionInDialog = recording.scope.transaction
    composeRule.runOnIdle { isDialogShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenInDialog).isEqualTo("/picker")
    assertThat(transactionInDialog?.name).isEqualTo("/picker")
    assertThat(transactionInDialog?.isFinished).isTrue()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.recordedScreens).containsExactly("/home", "/picker").inOrder()
    assertThat(recording.scope.transaction).isSameInstanceAs(homeTransaction)
    assertThat(recording.scope.transaction?.isFinished).isFalse()
  }

  @Test
  fun `a Dialog opened from another Dialog records until it closes, then the one beneath is restored`() {
    val isPickerShown = mutableStateOf(true)
    val isDetailShown = mutableStateOf(false)
    composeRule.setContent {
      recording.ManualNavEffect(listOf(Home))
      if (isPickerShown.value) {
        Dialog(onDismissRequest = {}) {
          recording.ManualNavEffect(listOf(Picker))
          if (isDetailShown.value) {
            Dialog(onDismissRequest = {}) { recording.ManualNavEffect(listOf(Detail)) }
          }
        }
      }
    }
    composeRule.waitForIdle()
    val homeTransaction = recording.transactions.first()
    val pickerTransaction = recording.transactions.last()

    composeRule.runOnIdle { isDetailShown.value = true }
    composeRule.waitForIdle()
    val screenInUpperDialog = recording.scope.screen
    composeRule.runOnIdle { isDetailShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenInUpperDialog).isEqualTo("/detail")
    assertThat(recording.scope.screen).isEqualTo("/picker")
    assertThat(recording.scope.transaction).isSameInstanceAs(pickerTransaction)
    assertThat(pickerTransaction.isFinished).isFalse()

    composeRule.runOnIdle { isPickerShown.value = false }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home", "/picker", "/detail").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/home")
    assertThat(recording.scope.transaction).isSameInstanceAs(homeTransaction)
    assertThat(homeTransaction.isFinished).isFalse()
  }

  @Test
  fun `a Dialog opened from a ComponentDialog records until it closes, then the one beneath is restored`() {
    val isDetailShown = mutableStateOf(false)
    composeRule.setContent { recording.ManualNavEffect(listOf(Home)) }
    composeRule.runOnIdle {
      val picker = ComponentDialog(composeRule.activity)
      picker.setContentView(
        ComposeView(picker.context).apply {
          setContent {
            recording.ManualNavEffect(listOf(Picker))
            if (isDetailShown.value) {
              Dialog(onDismissRequest = {}) { recording.ManualNavEffect(listOf(Detail)) }
            }
          }
        },
      )
      picker.show()
    }
    composeRule.waitForIdle()
    val pickerTransaction = recording.transactions.last()

    composeRule.runOnIdle { isDetailShown.value = true }
    composeRule.waitForIdle()
    val screenInUpperDialog = recording.scope.screen
    composeRule.runOnIdle { isDetailShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenInUpperDialog).isEqualTo("/detail")
    assertThat(recording.recordedScreens).containsExactly("/home", "/picker", "/detail").inOrder()
    assertThat(recording.scope.screen).isEqualTo("/picker")
    assertThat(recording.scope.transaction).isSameInstanceAs(pickerTransaction)
    assertThat(pickerTransaction.isFinished).isFalse()
  }

  // endregion

  // region sibling NavDisplays

  @Test
  fun `the first of two sibling NavDisplays records its screen once the second leaves`() {
    val isSecondShown = mutableStateOf(true)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home))
      if (isSecondShown.value) {
        recording.InstrumentedNavDisplay(listOf(Detail))
      }
    }
    composeRule.waitForIdle()
    val screenBefore = recording.scope.screen
    val screensBefore = recording.recordedScreens

    composeRule.runOnIdle { isSecondShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenBefore).isEqualTo("/detail")
    assertThat(recording.recordedScreens).isEqualTo(screensBefore + "/home")
    assertThat(recording.scope.screen).isEqualTo("/home")
  }

  @Test
  fun `sibling NavDisplays that leave in one frame clear the scope`() {
    val areShown = mutableStateOf(true)
    composeRule.setContent {
      if (areShown.value) {
        recording.InstrumentedNavDisplay(listOf(Home))
        recording.InstrumentedNavDisplay(listOf(Detail))
      }
    }
    composeRule.waitForIdle()
    val screenBefore = recording.scope.screen

    composeRule.runOnIdle { areShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenBefore).isEqualTo("/detail")
    assertThat(recording.scope.screen).isNull()
    assertThat(recording.scope.transaction).isNull()
    assertThat(recording.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
    assertThat(recording.transactions.filterNot { it.isFinished }).isEmpty()
  }

  @Test
  fun `sibling NavDisplays in subcompositions that leave in one frame clear the scope`() {
    val areShown = mutableStateOf(true)
    composeRule.setContent {
      if (areShown.value) {
        Subcomposed { recording.InstrumentedNavDisplay(listOf(Home)) }
        Subcomposed { recording.InstrumentedNavDisplay(listOf(Detail)) }
      }
    }
    composeRule.waitForIdle()
    val screenBefore = recording.scope.screen

    composeRule.runOnIdle { areShown.value = false }
    composeRule.waitForIdle()

    assertThat(screenBefore).isEqualTo("/detail")
    assertThat(recording.scope.screen).isNull()
    assertThat(recording.scope.transaction).isNull()
    assertThat(recording.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
    assertThat(recording.transactions.filterNot { it.isFinished }).isEmpty()
  }

  // endregion

  // region owners

  @Test
  fun `a manual nav effect with its own LocalLifecycleOwner records instead of the NavDisplay beside it`() {
    val destination = TestOwner()
    val backStack = mutableStateListOf<Any>(Home)
    composeRule.setContent {
      // Navigation 2 provides a LocalLifecycleOwner to each destination, but not a View tree owner.
      CompositionLocalProvider(LocalLifecycleOwner provides destination) {
        recording.ManualNavEffect(backStack, customMapper)
        recording.InstrumentedNavDisplay(backStack)
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += Detail }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens)
      .containsExactly("/custom-home", "/custom-detail")
      .inOrder()
  }

  @Test
  fun `destroying an Activity with several nav effects records nothing more`() {
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home))
      recording.InstrumentedNavDisplay(listOf(Detail))
      Subcomposed { recording.ManualNavEffect(listOf(Picker)) }
    }
    composeRule.waitForIdle()
    val screensBefore = recording.recordedScreens

    composeRule.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)

    assertThat(recording.recordedScreens).isEqualTo(screensBefore)
    assertThat(recording.scope.screen).isNull()
    assertThat(recording.transactions.all { it.isFinished }).isTrue()
  }

  @Test
  fun `destroying an Activity whose Navigation 2 destination has a manual nav effect records nothing more`() {
    val destination = TestOwner()
    composeRule.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides destination) {
        recording.InstrumentedNavDisplay(listOf(Home))
        recording.ManualNavEffect(listOf(Home))
      }
    }
    composeRule.waitForIdle()
    val screensBefore = recording.recordedScreens

    composeRule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.DESTROYED }
    composeRule.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)

    assertThat(recording.recordedScreens).isEqualTo(screensBefore)
    assertThat(recording.scope.screen).isNull()
  }

  // endregion

  private class TestOwner : LifecycleOwner {
    override val lifecycle =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }

  /** Fades from a login screen to a home screen, each of which has its own back stack. */
  private class LoginToHomeFade(private val recording: NavRecording) {

    val isLoggedIn = mutableStateOf(false)

    val composedScreens = mutableListOf<Any>()

    /** The name of the scope's transaction when each screen's `LaunchedEffect` ran. */
    val transactionsAtLaunch = mutableMapOf<Any, String?>()

    @Composable
    fun Content(navEffect: @Composable (backStack: List<Any>) -> Unit) {
      Crossfade(isLoggedIn.value, animationSpec = tween(FADE_MILLIS)) { isHome ->
        val screen: Any = if (isHome) Home else Login
        navEffect(listOf(screen))
        LaunchedEffect(Unit) { transactionsAtLaunch[screen] = recording.scope.transaction?.name }
        DisposableEffect(Unit) {
          composedScreens += screen
          onDispose { composedScreens -= screen }
        }
      }
    }
  }

  private companion object {
    const val FADE_MILLIS = 300
  }
}
