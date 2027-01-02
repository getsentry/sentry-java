package io.sentry.compose.navigation3.internal.sagp

import android.app.Application
import android.content.ComponentName
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.internal.NavRecording
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavAutoInstrumentationTest {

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

  @Serializable @SerialName("profile") private data class Profile(val id: String)

  @Serializable @SerialName("tab") private data object Tab

  @Serializable @SerialName("tab_detail") private data object TabDetail

  private data object NotSerializable

  private val recording = NavRecording()

  // region decorated entries

  @Test
  fun `returns the entries the entry provider creates for each back stack key, in back stack order`() {
    val providedKeys = mutableListOf<Any>()
    lateinit var entries: List<NavEntry<Any>>

    composeRule.setContent {
      entries =
        recording.rememberAutoNavEntries(listOf(Home, Profile("1"))) { key ->
          providedKeys += key
          NavEntry(key, contentKey = "content:$key", metadata = mapOf("key" to key.toString())) {}
        }
    }
    composeRule.waitForIdle()

    assertThat(providedKeys).containsExactly(Home, Profile("1")).inOrder()
    assertThat(entries.map { it.contentKey })
      .containsExactly("content:$Home", "content:${Profile("1")}")
      .inOrder()
    assertThat(entries.map { it.metadata })
      .containsExactly(mapOf("key" to Home.toString()), mapOf("key" to Profile("1").toString()))
      .inOrder()
  }

  @Test
  fun `returned entries render their content through the entry decorators`() {
    val rendered = mutableListOf<String>()
    val decorator =
      NavEntryDecorator<Any> { entry ->
        rendered += "decorator(${entry.contentKey})"
        entry.Content()
      }

    composeRule.setContent {
      val entries =
        recording.rememberAutoNavEntries(listOf(Home), listOf(decorator)) { key ->
          NavEntry(key, contentKey = "home") { rendered += "content($it)" }
        }
      entries.last().Content()
    }
    composeRule.waitForIdle()

    assertThat(rendered).containsExactly("decorator(home)", "content($Home)").inOrder()
  }

  /** `rememberDecoratedNavEntries` documents that it reacts to an observable decorator list. */
  @Test
  fun `returned entries render through a decorator added to an observable decorator list`() {
    val decorated = mutableListOf<Any>()
    val decorators = mutableStateListOf<NavEntryDecorator<Any>>()
    composeRule.setContent {
      recording
        .rememberAutoNavEntries(listOf(Home), decorators) { NavEntry(it, contentKey = "home") {} }
        .last()
        .Content()
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle {
      decorators +=
        NavEntryDecorator<Any> { entry ->
          decorated += entry.contentKey
          entry.Content()
        }
    }
    composeRule.waitForIdle()

    assertThat(decorated).contains("home")
  }

  @Test
  fun `exceptions thrown by the entry provider propagate unchanged`() {
    val exception = IllegalStateException("entry provider failed")

    val thrown =
      assertThrows(IllegalStateException::class.java) {
        composeRule.setContent {
          recording.rememberAutoNavEntries(listOf(Home)) { throw exception }
        }
        composeRule.waitForIdle()
      }

    assertThat(thrown).isSameInstanceAs(exception)
  }

  // endregion

  // region recording navigation

  @Test
  fun `records each screen of a NavDisplay under its serial name`() {
    val backStack = mutableStateListOf<Any>(Home)
    composeRule.setContent { recording.InstrumentedNavDisplay(backStack) }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += Profile("1") }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home", "/profile").inOrder()
    assertThat(recording.transactions.map { it.name })
      .containsExactly("/home", "/profile")
      .inOrder()
    assertThat(recording.scope.screen).isEqualTo("/profile")
  }

  @Test
  fun `records no route arguments`() {
    composeRule.setContent { recording.InstrumentedNavDisplay(listOf(Profile("secret"))) }
    composeRule.waitForIdle()

    assertThat(recording.breadcrumbs.single().data).containsExactly("to", "/profile")
    assertThat(recording.transactions.single().getData("arguments")).isNull()
  }

  @Test
  fun `records a screen without a serial name as unknown`() {
    composeRule.setContent { recording.InstrumentedNavDisplay(listOf(NotSerializable)) }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/unknown")
    assertThat(recording.scope.screen).isEqualTo("/unknown")
  }

  @Test
  fun `an entry's own effects run with the entry's nav transaction bound`() {
    val backStack = mutableStateListOf<Any>(Home)
    val boundTransactions = mutableMapOf<Any, String?>()
    composeRule.setContent {
      recording.InstrumentedNavDisplay(backStack) { key ->
        DisposableEffect(Unit) {
          boundTransactions[key] = recording.scope.transaction?.name
          onDispose {}
        }
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += Profile("1") }
    composeRule.waitForIdle()

    assertThat(boundTransactions).containsExactly(Home, "/home", Profile("1"), "/profile")
  }

  // endregion

  // region owner

  @Test
  fun `an auto nav effect belongs to the View tree's LifecycleOwner, not to the LocalLifecycleOwner`() {
    val entryOwner = TestOwner()
    composeRule.setContent {
      CompositionLocalProvider(LocalLifecycleOwner provides entryOwner) {
        recording.InstrumentedNavDisplay(listOf(Home))
      }
    }
    composeRule.waitForIdle()
    val homeTransaction = recording.transactions.single()

    // The destruction of an auto nav effect's owner would finish its nav transaction.
    composeRule.runOnIdle { entryOwner.lifecycle.currentState = Lifecycle.State.DESTROYED }
    composeRule.waitForIdle()

    assertThat(homeTransaction.isFinished).isFalse()
    assertThat(recording.scope.transaction).isSameInstanceAs(homeTransaction)
    assertThat(recording.scope.screen).isEqualTo("/home")
  }

  @Test
  fun `without a View tree LifecycleOwner, records nothing but still returns the entries`() {
    lateinit var entries: List<NavEntry<Any>>

    composeRule.setContent {
      // A View that isn't attached to a hierarchy has no View tree LifecycleOwner.
      CompositionLocalProvider(LocalView provides View(LocalView.current.context)) {
        entries =
          recording.rememberAutoNavEntries(listOf(Home)) { NavEntry(it, contentKey = "home") {} }
      }
    }
    composeRule.waitForIdle()

    assertThat(entries.map { it.contentKey }).containsExactly("home")
    assertThat(recording.breadcrumbs).isEmpty()
    assertThat(recording.transactions).isEmpty()
    assertThat(recording.scope.screen).isNull()
  }

  @Test
  fun `without a View tree LifecycleOwner, logs once that the NavDisplay is skipped`() {
    val logger = mock<ILogger>()
    recording.options.isDebug = true
    recording.options.setLogger(logger)
    val backStack = mutableStateListOf<Any>(Home)
    composeRule.setContent {
      val view = LocalView.current
      CompositionLocalProvider(LocalView provides remember { View(view.context) }) {
        recording.InstrumentedNavDisplay(backStack)
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += Profile("1") }
    composeRule.waitForIdle()

    verify(logger)
      .log(
        eq(SentryLevel.DEBUG),
        argThat<String> { startsWith("Nav3 auto-instrumentation skipped a NavDisplay") },
      )
  }

  // endregion

  // region nesting

  @Test
  fun `a NavDisplay in an instrumented one's entry records nothing`() {
    val innerBackStack = mutableStateListOf<Any>(Tab)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home)) {
        recording.InstrumentedNavDisplay(innerBackStack)
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { innerBackStack += TabDetail }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home")
    assertThat(recording.transactions.map { it.name }).containsExactly("/home")
  }

  @Test
  fun `a NavDisplay in a Dialog shown from an instrumented one's entry records nothing`() {
    composeRule.setContent {
      recording.InstrumentedNavDisplay(listOf(Home)) {
        Dialog(onDismissRequest = {}) { recording.InstrumentedNavDisplay(listOf(Tab)) }
      }
    }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home")
    assertThat(recording.scope.screen).isEqualTo("/home")
  }

  @Test
  fun `a NavDisplay shown by an instrumented one's entry decorator records nothing, even when both leave`() {
    val decoratorBackStack = mutableStateListOf<Any>(Tab)
    val decorator =
      NavEntryDecorator<Any> { entry ->
        recording.InstrumentedNavDisplay(decoratorBackStack)
        entry.Content()
      }
    val isShown = mutableStateOf(true)
    composeRule.setContent {
      if (isShown.value) {
        recording.InstrumentedNavDisplay(listOf(Home), listOf(decorator))
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { decoratorBackStack += TabDetail }
    composeRule.waitForIdle()
    composeRule.runOnIdle { isShown.value = false }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home")
    assertThat(recording.transactions.map { it.name }).containsExactly("/home")
    assertThat(recording.scope.screen).isNull()
  }

  @Test
  fun `a nested NavDisplay records nothing when it leaves together with the outer one`() {
    val isShown = mutableStateOf(true)
    composeRule.setContent {
      if (isShown.value) {
        recording.InstrumentedNavDisplay(listOf(Home)) {
          recording.InstrumentedNavDisplay(listOf(Tab))
        }
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isShown.value = false }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home")
    assertThat(recording.scope.screen).isNull()
  }

  @Test
  fun `the outer NavDisplay keeps recording after a nested one leaves`() {
    val outerBackStack = mutableStateListOf<Any>(Home)
    val isNestedShown = mutableStateOf(true)
    composeRule.setContent {
      recording.InstrumentedNavDisplay(outerBackStack) {
        if (isNestedShown.value) {
          recording.InstrumentedNavDisplay(listOf(Tab))
        }
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isNestedShown.value = false }
    composeRule.waitForIdle()
    composeRule.runOnIdle { outerBackStack += Profile("1") }
    composeRule.waitForIdle()

    assertThat(recording.recordedScreens).containsExactly("/home", "/profile").inOrder()
  }

  // endregion

  private class TestOwner : LifecycleOwner {
    override val lifecycle =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }
}
