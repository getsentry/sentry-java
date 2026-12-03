package io.sentry.compose.navigation3

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation3.runtime.NavEntry
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventHandler
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.ISpan
import io.sentry.ITransaction
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.compose.SentryTraced
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavEntryProviderIntegrationTest {
  @get:Rule(order = 1)
  val registerActivity =
    object : TestWatcher() {
      override fun starting(description: Description?) {
        val application: Application = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(application.packageManager)
          .addActivityIfNotPresent(ComponentName(application, ComponentActivity::class.java))
      }
    }

  @get:Rule(order = 2) val composeRule = createAndroidComposeRule<ComponentActivity>()

  @After
  fun closeSentry() {
    composeRule.runOnUiThread { Sentry.close() }
  }

  @Test
  fun `predictive back commits the measured preview to the destination transaction`() {
    val fixture = Fixture.create(composeRule)
    val outgoing = composeRule.runOnIdle { currentTransaction() }

    composeRule.runOnIdle { fixture.input.backStarted(NavigationEvent()) }
    composeRule.runOnIdle {
      assertThat(fixture.previewCompositions).isGreaterThan(0)
      assertThat(currentTransaction()).isSameInstanceAs(outgoing)
      assertThat(outgoing.compositionSpans().map { it.description }).containsExactly("Detail")
    }

    val committedAt = composeRule.runOnIdle {
      Sentry.getCurrentScopes().options.epochClock.now().epochNanos().also {
        fixture.input.backCompleted()
      }
    }

    composeRule.runOnIdle {
      val destination = currentTransaction()
      assertThat(destination.name).isEqualTo("/List")
      val composition = destination.compositionSpans().single()
      assertThat(composition.description).isEqualTo("List")
      assertThat(composition.startDate.isBefore(destination.startDate)).isFalse()
      assertThat(composition.finishDate!!.nanoTimestamp()).isAtMost(committedAt)
      assertThat(outgoing.compositionSpans().map { it.description }).containsExactly("Detail")
    }
  }

  @Test
  fun `predictive back retains preview measurements when onBack replaces an immutable stack`() {
    val fixture = Fixture.create(composeRule, replaceStackOnPop = true)
    val outgoing = composeRule.runOnIdle { currentTransaction() }
    composeRule.runOnIdle { fixture.input.backStarted(NavigationEvent()) }
    composeRule.runOnIdle { assertThat(fixture.previewCompositions).isGreaterThan(0) }

    composeRule.mainClock.autoAdvance = false
    val committedAt = composeRule.runOnUiThread {
      val committedAt = Sentry.getCurrentScopes().options.epochClock.now().epochNanos()
      fixture.input.backCompleted()
      assertThat(fixture.backStack).containsExactly(Route.List)
      assertThat(currentTransaction()).isSameInstanceAs(outgoing)
      committedAt
    }
    composeRule.mainClock.autoAdvance = true

    composeRule.runOnIdle {
      val destination = currentTransaction()
      assertThat(destination.name).isEqualTo("/List")
      val composition = destination.compositionSpans().single()
      assertThat(composition.description).isEqualTo("List")
      assertThat(composition.finishDate!!.nanoTimestamp()).isAtMost(committedAt)
    }
  }

  @Test
  fun `cancelling predictive back leaves the current transaction with only its own composition`() {
    val fixture = Fixture.create(composeRule)
    val outgoing = composeRule.runOnIdle { currentTransaction() }
    composeRule.runOnIdle { fixture.input.backStarted(NavigationEvent()) }
    composeRule.runOnIdle { assertThat(fixture.previewCompositions).isGreaterThan(0) }

    composeRule.runOnIdle { fixture.input.backCancelled() }

    composeRule.runOnIdle {
      assertThat(currentTransaction()).isSameInstanceAs(outgoing)
      assertThat(outgoing.compositionSpans().map { it.description }).containsExactly("Detail")
    }
  }

  @Test
  fun `destination composition in the same pass as a pop belongs to the destination transaction`() {
    val fixture = Fixture.create(composeRule)
    val outgoing = composeRule.runOnIdle { currentTransaction() }

    composeRule.runOnIdle { fixture.pop() }

    composeRule.runOnIdle {
      val destination = currentTransaction()
      assertThat(destination.name).isEqualTo("/List")
      assertThat(destination.compositionSpans().map { it.description }).containsExactly("List")
      assertThat(outgoing.compositionSpans().map { it.description }).containsExactly("Detail")
    }
  }

  private fun currentTransaction(): ITransaction =
    checkNotNull(Sentry.getCurrentScopes().transaction)

  private fun ITransaction.compositionSpans(): List<ISpan> = spans.filter {
    it.operation == "ui.compose"
  }

  private enum class Route {
    List,
    Detail,
  }

  private class Fixture(private val replaceStackOnPop: Boolean) {
    private val mutableBackStack = mutableStateListOf(Route.List, Route.Detail)
    private val immutableBackStack = mutableStateOf(listOf(Route.List, Route.Detail))
    val backStack: List<Route>
      get() = if (replaceStackOnPop) immutableBackStack.value else mutableBackStack

    fun pop() {
      if (replaceStackOnPop) {
        immutableBackStack.value = immutableBackStack.value.dropLast(1)
      } else {
        mutableBackStack.removeAt(mutableBackStack.lastIndex)
      }
    }

    val input = DirectNavigationEventInput()
    var previewCompositions = 0
      private set

    private val isPreviewing = mutableStateOf(false)
    private val dispatcherOwner =
      object : NavigationEventDispatcherOwner {
        override val navigationEventDispatcher = NavigationEventDispatcher()
      }

    private fun registerInput() {
      dispatcherOwner.navigationEventDispatcher.addInput(input)
      dispatcherOwner.navigationEventDispatcher.addHandler(
        object : NavigationEventHandler<NavigationEventInfo>(NavigationEventInfo.None, true) {
          override fun onBackStarted(event: NavigationEvent) {
            isPreviewing.value = true
          }

          override fun onBackCompleted() {
            pop()
            isPreviewing.value = false
          }

          override fun onBackCancelled() {
            isPreviewing.value = false
          }
        },
      )
    }

    @Composable
    private fun Display() {
      CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides dispatcherOwner) {
        val provider =
          rememberSentryNavEntryProvider(
            backStack = backStack,
            backStackEntryMapper = { SentryBackStackEntry(it.name) },
            entryProvider = { route ->
              NavEntry(route) {
                SentryTraced(tag = it.name, enableUserInteractionTracing = false) {
                  if (it == Route.List && backStack.last() == Route.Detail) {
                    SideEffect { previewCompositions++ }
                  }
                }
              }
            },
          )
        val visibleRoutes =
          if (isPreviewing.value) backStack.takeLast(2) else listOf(backStack.last())
        for (route in visibleRoutes) {
          key(route) { provider(route).Content() }
        }
      }
    }

    companion object {
      fun create(
        rule: AndroidComposeTestRule<*, ComponentActivity>,
        replaceStackOnPop: Boolean = false,
      ): Fixture {
        val fixture = Fixture(replaceStackOnPop)
        rule.runOnUiThread {
          Sentry.init(
            { options: SentryOptions ->
              options.dsn = "https://key@sentry.io/proj"
              options.tracesSampleRate = 1.0
              options.idleTimeout = null
              options.deadlineTimeout = 0
              options.beforeSendTransaction = SentryOptions.BeforeSendTransactionCallback { _, _ ->
                null
              }
            },
            true,
          )
          fixture.registerInput()
        }
        rule.setContent { fixture.Display() }
        return fixture
      }
    }
  }
}
