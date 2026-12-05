package io.sentry.compose.navigation3.internal

import android.app.Application
import android.content.ComponentName
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import io.sentry.SentryTracer
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGateListener
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Composes manual and auto-instrumented `SentryNavEffect`s side by side, sharing one
 * [NavEffectGate] and one [NavLeaseCoordinator], to check that the gate keeps them from recording
 * the same navigation twice.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class GatedNavEffectIntegrationTest {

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

  @Test
  fun `a manual and an auto effect on the same back stack record each navigation once`() {
    val fixture = Fixture.create(composeRule.activity)
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      // The host app calls its effect before its NavDisplay, which auto-instrumentation observes.
      fixture.ManualNavEffect(backStack)
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Profile")
      .inOrder()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/Profile").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Profile")
  }

  @Test
  fun `known limitation - a manual effect after its NavDisplay or in an entry records the first screen twice`() {
    val fixture = Fixture.create(composeRule.activity)
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      // Unsupported placement: the host app calls its effect after its NavDisplay, so the auto
      // effect records the first screen before the manual effect takes over and records it again.
      // Entries compose inside their NavDisplay, after its auto effect, so they order the same way.
      fixture.AutoNavEffect(backStack)
      fixture.ManualNavEffect(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Home", "/Profile")
      .inOrder()
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/Home", "/Profile")
      .inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Profile")
  }

  @Test
  fun `nested auto effects in one nav root record only the outer effect's navigation`() {
    val fixture = Fixture.create(composeRule.activity)
    val outerBackStack = mutableStateListOf("Home")
    val innerBackStack = mutableStateListOf("Tab")
    composeRule.setContent {
      fixture.AutoNavEffect(outerBackStack)
      fixture.AutoNavEffect(innerBackStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { innerBackStack += "TabDetail" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `when the outer auto effect leaves composition, the inner auto effect records its current top entry`() {
    val fixture = Fixture.create(composeRule.activity)
    val outerBackStack = mutableStateListOf("Home")
    val innerBackStack = mutableStateListOf("Tab")
    val isOuterShown = mutableStateOf(true)
    composeRule.setContent {
      if (isOuterShown.value) {
        fixture.AutoNavEffect(outerBackStack)
      }
      fixture.AutoNavEffect(innerBackStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { innerBackStack += "TabDetail" }
    composeRule.waitForIdle()
    val outerTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isOuterShown.value = false }
    composeRule.waitForIdle()

    assertThat(outerTransaction.isFinished).isTrue()
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/TabDetail")
      .inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/TabDetail")
    assertThat(fixture.scope.screen).isEqualTo("/TabDetail")
  }

  @Test
  fun `a manual effect added after an auto effect in the same nav root stops the auto effect's recording`() {
    val fixture = Fixture.create(composeRule.activity)
    val autoBackStack = mutableStateListOf("Home")
    val isManualShown = mutableStateOf(false)
    composeRule.setContent {
      fixture.AutoNavEffect(autoBackStack)
      if (isManualShown.value) {
        fixture.ManualNavEffect(listOf("Settings"))
      }
    }
    composeRule.waitForIdle()
    val autoTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isManualShown.value = true }
    composeRule.waitForIdle()
    composeRule.runOnIdle { autoBackStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(autoTransaction.isFinished).isTrue()
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Settings")
      .inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Settings")
    assertThat(fixture.scope.screen).isEqualTo("/Settings")
  }

  @Test
  fun `known limitation - a manual effect inside a subcomposition records the first screen twice`() {
    val fixture = Fixture.create(composeRule.activity)
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      Subcomposition { fixture.ManualNavEffect(backStack) }
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Home", "/Profile")
      .inOrder()
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/Home", "/Profile")
      .inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Profile")
  }

  @Test
  fun `an auto effect in another nav root records while a manual effect is present`() {
    val fixture = Fixture.create(composeRule.activity)
    val manualBackStack = mutableStateListOf("Home")
    val otherBackStack = mutableStateListOf("Tab")
    composeRule.setContent {
      fixture.ManualNavEffect(manualBackStack)
      fixture.AutoNavEffect(otherBackStack, navRoot = fixture.otherNavRoot)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { otherBackStack += "TabDetail" }
    composeRule.waitForIdle()

    // Only breadcrumbs: the coordinator, not the gate, decides which root's transactions and screen
    // reach the scope.
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Tab", "/TabDetail")
      .inOrder()
  }

  @Test
  fun `when a manual effect and an auto effect in its subcomposition leave together, the auto effect never records`() {
    val fixture = Fixture.create(composeRule.activity)
    val manualBackStack = mutableStateListOf("Home")
    val autoBackStack = mutableStateListOf("Tab")
    val isSignedIn = mutableStateOf(true)
    composeRule.setContent {
      if (isSignedIn.value) {
        fixture.ManualNavEffect(manualBackStack)
        Subcomposition { fixture.AutoNavEffect(autoBackStack) }
      }
    }
    composeRule.waitForIdle()
    val manualTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isSignedIn.value = false }
    composeRule.waitForIdle()

    assertThat(manualTransaction.isFinished).isTrue()
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
  }

  @Test
  fun `a manual effect without a View tree lifecycle owner records but keeps no auto effect dormant`() {
    val fixture = Fixture.create(composeRule.activity)
    val backStack = mutableStateListOf("Home")
    composeRule.setContent {
      // A View that isn't attached to a hierarchy has no View tree lifecycle owner.
      CompositionLocalProvider(LocalView provides View(LocalView.current.context)) {
        fixture.ManualNavEffect(backStack)
      }
    }
    composeRule.waitForIdle()

    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")

    composeRule.runOnIdle {
      val listener = RecordingListener()
      val registration = fixture.gate.registerAuto(composeRule.activity, listener)
      assertThat(listener.activations).isEqualTo(1)
      registration.dispose()
    }
  }

  /** Composes [content] in a subcomposition during layout, as `BoxWithConstraints` does. */
  @Composable
  private fun Subcomposition(content: @Composable () -> Unit) {
    SubcomposeLayout { constraints ->
      val placeables = subcompose(Unit, content).map { it.measure(constraints) }
      layout(0, 0) { placeables.forEach { it.place(0, 0) } }
    }
  }

  private class Fixture private constructor(private val activity: ComponentActivity) {

    val options =
      SentryOptions().apply {
        dsn = "http://key@localhost/proj"
        setTracesSampleRate(1.0)
        isEnableScreenTracking = true
        idleTimeout = null
        deadlineTimeout = 0
      }
    val scope = Scope(options)
    val scopes = mock<IScopes>()
    val coordinator = NavLeaseCoordinator()
    val gate = NavEffectGate()
    val navOptions = SentryNavOptions()
    val mapper = BackStackEntryMapper<String> { SentryBackStackEntry(it) }

    val otherNavRoot: LifecycleOwner = ResumedOwner()

    val breadcrumbs = mutableListOf<Breadcrumb>()
    val transactions = mutableListOf<SentryTracer>()

    init {
      whenever(scopes.options).thenReturn(options)
      whenever(scopes.getSpan()).thenAnswer { scope.span }
      doAnswer {
          (it.arguments[0] as ScopeCallback).run(scope)
          null
        }
        .whenever(scopes)
        .configureScope(any())
      doAnswer {
          val transactionContext = it.arguments[0] as TransactionContext
          val transactionOptions = it.arguments[1] as TransactionOptions
          SentryTracer(transactionContext, scopes, transactionOptions).also(transactions::add)
        }
        .whenever(scopes)
        .startTransaction(any<TransactionContext>(), any<TransactionOptions>())
      doAnswer {
          breadcrumbs += it.arguments[0] as Breadcrumb
          null
        }
        .whenever(scopes)
        .addBreadcrumb(any<Breadcrumb>(), any<Hint>())
    }

    @Composable
    fun ManualNavEffect(backStack: List<String>) {
      CoordinatedNavEffect(backStack, mapper, navOptions, scopes, coordinator, gate)
    }

    /** Defaults to the [activity] as nav root, the View tree owner its compositions see. */
    @Composable
    fun AutoNavEffect(backStack: List<String>, navRoot: LifecycleOwner = activity) {
      GatedNavEffect(backStack, mapper, navOptions, scopes, coordinator, gate, navRoot)
    }

    companion object {
      fun create(activity: ComponentActivity): Fixture = Fixture(activity)
    }
  }

  private class RecordingListener : NavEffectGateListener {
    var activations = 0

    override fun onActivated() {
      activations++
    }

    override fun onDeactivated() = Unit
  }

  private class ResumedOwner : LifecycleOwner {
    override val lifecycle =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }
}
