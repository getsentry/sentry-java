package io.sentry.compose.navigation3

import android.app.Application
import android.content.ComponentName
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.ILogger
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.SentryTracer
import io.sentry.SpanStatus
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.internal.SentryNavEffectInternal
import io.sentry.compose.navigation3.internal.contract.TRANSACTION_ARGUMENTS_KEY
import io.sentry.compose.navigation3.internal.lifecycle.ContributorKind
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import io.sentry.compose.navigation3.internal.loggedAutoWithoutViewTreeOwner
import io.sentry.compose.navigation3.internal.loggedManualWithoutViewTreeOwner
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Composes manual and auto-instrumented `SentryNavEffect`s side by side, sharing one
 * [NavLeaseCoordinator], to check that the effects of one nav root contribute to it one at a time,
 * so that they don't record the same navigation twice.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryNavEffectContributorIntegrationTest {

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

  @Before
  fun resetLogOnceFlags() {
    loggedManualWithoutViewTreeOwner.set(false)
    loggedAutoWithoutViewTreeOwner.set(false)
  }

  @Test
  fun `a manual and an auto effect on the same back stack record each navigation once`() {
    val fixture = Fixture()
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
    val fixture = Fixture()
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
  fun `known limitation - a manual effect inside a subcomposition records the first screen twice`() {
    val fixture = Fixture()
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
  fun `nested auto effects in one nav root record only the outer effect's navigation`() {
    val fixture = Fixture()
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
  fun `a manual effect beside the outer NavDisplay records a hoisted inner back stack`() {
    val fixture = Fixture()
    val outerBackStack = mutableStateListOf("Home")
    val innerBackStack = mutableStateListOf("Settings")
    composeRule.setContent {
      fixture.ManualNavEffect(innerBackStack)
      fixture.AutoNavEffect(outerBackStack)
      fixture.AutoNavEffect(innerBackStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { innerBackStack += "Privacy" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Settings", "/Privacy")
      .inOrder()
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Settings", "/Privacy")
      .inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Privacy")
  }

  @Test
  fun `when the outer auto effect leaves composition, the inner auto effect records its current top entry`() {
    val fixture = Fixture()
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
    // The inner effect dropped its "/TabDetail" breadcrumb while shadowed, and promotion adds none.
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/TabDetail")
      .inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/TabDetail")
    assertThat(fixture.scope.screen).isEqualTo("/TabDetail")
  }

  @Test
  fun `a manual effect added after an auto effect in the same nav root stops the auto effect's recording`() {
    val fixture = Fixture()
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
    assertThat(autoTransaction.status).isEqualTo(SpanStatus.OK)
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Settings")
      .inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Settings")
    assertThat(fixture.scope.screen).isEqualTo("/Settings")
  }

  @Test
  fun `when a manual effect joins a root whose auto effect published, the manual effect's screen is bound after the same composition`() {
    val fixture = Fixture()
    val isManualShown = mutableStateOf(false)
    composeRule.setContent {
      fixture.AutoNavEffect(listOf("Home"))
      if (isManualShown.value) {
        fixture.ManualNavEffect(listOf("Settings"))
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isManualShown.value = true }
    composeRule.waitForIdle()

    assertThat(fixture.scope.screen).isEqualTo("/Settings")
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Settings")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/Settings").inOrder()
  }

  @Test
  fun `when the manual effect leaves composition, the re-promoted auto effect starts a new transaction for its current top entry`() {
    val fixture = Fixture()
    val backStack = mutableStateListOf("Home")
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        fixture.ManualNavEffect(backStack)
      }
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()
    val manualTransaction = fixture.transactions.last()

    composeRule.runOnIdle { isManualShown.value = false }
    composeRule.waitForIdle()

    assertThat(manualTransaction.isFinished).isTrue()
    assertThat(manualTransaction.status).isEqualTo(SpanStatus.OK)
    val autoTransaction = fixture.scope.transaction
    assertThat(autoTransaction).isNotSameInstanceAs(manualTransaction)
    assertThat(autoTransaction?.name).isEqualTo("/Profile")
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Profile")
      .inOrder()
  }

  @Test
  fun `after the manual effect leaves, the auto effect records later navigation from its own top entry without manual arguments`() {
    val fixture = Fixture()
    val backStack = mutableStateListOf("Home")
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        fixture.ManualNavEffect(backStack, fixture.manualArgumentsMapper)
      }
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()
    composeRule.runOnIdle { isManualShown.value = false }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Settings" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Profile", "/Settings")
      .inOrder()
    assertThat(fixture.breadcrumbs.map { it.data.containsKey("to_arguments") })
      .containsExactly(true, true, false)
      .inOrder()
    val settingsBreadcrumb = fixture.breadcrumbs.last()
    assertThat(settingsBreadcrumb.data["from"]).isEqualTo("/Profile")
    assertThat(settingsBreadcrumb.data).doesNotContainKey("from_arguments")
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/Profile", "/Profile", "/Settings")
      .inOrder()
    val (manualProfile, autoProfile) = fixture.transactions.subList(1, 3)
    assertThat(manualProfile.getData(TRANSACTION_ARGUMENTS_KEY)).isNotNull()
    assertThat(autoProfile.getData(TRANSACTION_ARGUMENTS_KEY)).isNull()
    assertThat(autoProfile.eventId).isNotEqualTo(manualProfile.eventId)
    assertThat(fixture.transactions.dropLast(1).map { it.isFinished })
      .containsExactly(true, true, true)
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Settings")
  }

  @Test
  fun `a navigation applied in the same frame the manual effect leaves is recorded once by the auto effect`() {
    val fixture = Fixture()
    val backStack = mutableStateListOf("Home")
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        fixture.ManualNavEffect(backStack)
      }
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle {
      isManualShown.value = false
      backStack += "Profile"
    }
    composeRule.waitForIdle()

    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/Profile").inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Profile")
    assertThat(fixture.scope.screen).isEqualTo("/Profile")
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Profile")
      .inOrder()
  }

  @Test
  fun `of two manual effects in one nav root, the first records until it leaves and the second records after it`() {
    val fixture = Fixture()
    val firstBackStack = mutableStateListOf("Home")
    val secondBackStack = mutableStateListOf("Tab")
    val isFirstShown = mutableStateOf(true)
    composeRule.setContent {
      if (isFirstShown.value) {
        fixture.ManualNavEffect(firstBackStack)
      }
      fixture.ManualNavEffect(secondBackStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { secondBackStack += "TabDetail" }
    composeRule.waitForIdle()
    val firstTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isFirstShown.value = false }
    composeRule.waitForIdle()
    composeRule.runOnIdle { secondBackStack += "TabSettings" }
    composeRule.waitForIdle()

    assertThat(firstTransaction.isFinished).isTrue()
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/TabSettings")
      .inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/TabDetail")
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/TabDetail", "/TabSettings")
      .inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/TabSettings")
  }

  @Test
  fun `an auto effect whose back stack emptied while shadowed records nothing when the manual effect leaves`() {
    val fixture = Fixture()
    val autoBackStack = mutableStateListOf("Tab")
    val isManualShown = mutableStateOf(true)
    composeRule.setContent {
      if (isManualShown.value) {
        fixture.ManualNavEffect(listOf("Home"))
      }
      fixture.AutoNavEffect(autoBackStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { autoBackStack.clear() }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isManualShown.value = false }
    composeRule.waitForIdle()

    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.transactions.single().isFinished).isTrue()
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.scope.screen).isNull()
  }

  @Test
  fun `a shadowed auto effect records no signal that the manual effect disabled`() {
    val fixture = Fixture()
    val backStack = mutableStateListOf("Home")
    val manualOptions = SentryNavOptions {
      enableNavigationBreadcrumbs = false
      enableNavigationTransactions = false
    }
    composeRule.setContent {
      fixture.ManualNavEffect(backStack, options = manualOptions)
      fixture.AutoNavEffect(backStack)
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()

    assertThat(fixture.breadcrumbs).isEmpty()
    assertThat(fixture.transactions).isEmpty()
    assertThat(fixture.scope.screen).isEqualTo("/Profile")
  }

  @Test
  fun `replacing one auto-instrumented display with another in one frame records the new display's top entry once`() {
    val fixture = Fixture()
    val isSignedIn = mutableStateOf(false)
    composeRule.setContent {
      if (isSignedIn.value) {
        fixture.AutoNavEffect(listOf("Home"))
      } else {
        fixture.AutoNavEffect(listOf("SignIn"))
      }
    }
    composeRule.waitForIdle()
    val signInTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isSignedIn.value = true }
    composeRule.waitForIdle()

    assertThat(signInTransaction.isFinished).isTrue()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/SignIn", "/Home").inOrder()
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/SignIn", "/Home")
      .inOrder()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `a demote-then-promote cycle on one back stack records one breadcrumb per real change plus one at demotion`() {
    val fixture = Fixture()
    val backStack = mutableStateListOf("Home")
    val isManualShown = mutableStateOf(false)
    composeRule.setContent {
      fixture.AutoNavEffect(backStack)
      if (isManualShown.value) {
        fixture.ManualNavEffect(backStack)
      }
    }
    composeRule.waitForIdle()
    val counts = mutableListOf(fixture.breadcrumbs.size)

    composeRule.runOnIdle { isManualShown.value = true }
    composeRule.waitForIdle()
    counts += fixture.breadcrumbs.size

    composeRule.runOnIdle { isManualShown.value = false }
    composeRule.waitForIdle()
    counts += fixture.breadcrumbs.size

    composeRule.runOnIdle { backStack += "Profile" }
    composeRule.waitForIdle()
    counts += fixture.breadcrumbs.size

    assertThat(counts).containsExactly(1, 2, 2, 3).inOrder()
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Home", "/Profile")
      .inOrder()
  }

  @Test
  fun `an auto effect in another nav root records while a manual effect is present`() {
    val fixture = Fixture()
    val manualBackStack = mutableStateListOf("Home")
    val otherBackStack = mutableStateListOf("Tab")
    composeRule.setContent {
      fixture.ManualNavEffect(manualBackStack)
      fixture.InNavRoot(fixture.otherNavRoot) { fixture.AutoNavEffect(otherBackStack) }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { otherBackStack += "TabDetail" }
    composeRule.waitForIdle()

    // Only breadcrumbs: the lease policy between nav roots decides which root's transactions and
    // screen reach the scope.
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/Home", "/Tab", "/TabDetail")
      .inOrder()
  }

  @Test
  fun `when a manual effect and an auto effect in its subcomposition leave together, the auto effect never records`() {
    val fixture = Fixture()
    val isSignedIn = mutableStateOf(true)
    composeRule.setContent {
      if (isSignedIn.value) {
        fixture.ManualNavEffect(listOf("Home"))
        Subcomposition { fixture.AutoNavEffect(listOf("Tab")) }
      }
    }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isSignedIn.value = false }
    composeRule.waitForIdle()

    fixture.assertOnlyManualRecorded("/Home")
  }

  @Test
  fun `when a manual effect toggled in after an auto effect and the auto effect leave together, the auto effect never records`() {
    val fixture = Fixture()
    val isSignedIn = mutableStateOf(false)
    composeRule.setContent {
      if (isSignedIn.value) {
        Subcomposition { fixture.AutoNavEffect(listOf("Tab")) }
        fixture.ManualNavEffect(listOf("Home"))
      }
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { isSignedIn.value = true }
    composeRule.waitForIdle()

    composeRule.runOnIdle { isSignedIn.value = false }
    composeRule.waitForIdle()

    fixture.assertOnlyManualRecorded("/Home")
  }

  @Test
  fun `when a manual effect and an auto effect in its subcomposition leave with their destroyed activity, the auto effect never records`() {
    val fixture = Fixture()
    composeRule.setContent {
      fixture.ManualNavEffect(listOf("Home"))
      Subcomposition { fixture.AutoNavEffect(listOf("Tab")) }
    }
    composeRule.waitForIdle()

    composeRule.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)
    composeRule.waitForIdle()

    fixture.assertOnlyManualRecorded("/Home")
  }

  @Test
  fun `when a manual effect and an auto effect in its subcomposition leave together, a surviving auto effect records its latest top entry`() {
    val fixture = Fixture()
    val survivorBackStack = mutableStateListOf("Feed")
    val isSignedIn = mutableStateOf(true)
    composeRule.setContent {
      if (isSignedIn.value) {
        fixture.ManualNavEffect(listOf("Home"))
        Subcomposition { fixture.AutoNavEffect(listOf("Tab")) }
      }
      fixture.AutoNavEffect(survivorBackStack)
    }
    composeRule.waitForIdle()
    composeRule.runOnIdle { survivorBackStack += "FeedItem" }
    composeRule.waitForIdle()
    val manualTransaction = fixture.transactions.single()

    composeRule.runOnIdle { isSignedIn.value = false }
    composeRule.waitForIdle()

    assertThat(manualTransaction.isFinished).isTrue()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/FeedItem").inOrder()
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.scope.transaction?.name).isEqualTo("/FeedItem")
    assertThat(fixture.scope.screen).isEqualTo("/FeedItem")
  }

  @Test
  fun `a manual effect without a View tree lifecycle owner records but keeps no auto effect dormant`() {
    val fixture = Fixture()
    val logger = fixture.captureDebugLogs()
    composeRule.setContent {
      // A View that isn't attached to a hierarchy has no View tree lifecycle owner.
      CompositionLocalProvider(LocalView provides View(LocalView.current.context)) {
        // Composed first, so it would record "/Tab" if it joined the manual effect's nav root.
        fixture.AutoNavEffect(listOf("Tab"))
        fixture.ManualNavEffect(listOf("Home"))
      }
    }
    composeRule.waitForIdle()

    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    verify(logger, times(1))
      .log(
        eq(SentryLevel.DEBUG),
        eq(
          "SentryNavEffect found no View tree LifecycleOwner and uses LocalLifecycleOwner instead.",
        ),
      )
    verify(logger, times(1))
      .log(
        eq(SentryLevel.DEBUG),
        eq(
          "Navigation 3 auto-instrumentation is inactive for a NavDisplay without a View tree " +
            "LifecycleOwner.",
        ),
      )
  }

  /** Composes [content] in a subcomposition during layout, as `BoxWithConstraints` does. */
  @Composable
  private fun Subcomposition(content: @Composable () -> Unit) {
    SubcomposeLayout { constraints ->
      val placeables = subcompose(Unit, content).map { it.measure(constraints) }
      layout(0, 0) { placeables.forEach { it.place(0, 0) } }
    }
  }

  private class Fixture {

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

    /** Enables debug logging and returns the logger that receives it. */
    fun captureDebugLogs(): ILogger =
      mock<ILogger>().also {
        options.isDebug = true
        options.setLogger(it)
      }

    fun assertOnlyManualRecorded(manualRoute: String) {
      assertThat(transactions.map { it.name }).containsExactly(manualRoute)
      assertThat(transactions.single().isFinished).isTrue()
      assertThat(breadcrumbs.map { it.data["to"] }).containsExactly(manualRoute)
      assertThat(scope.transaction).isNull()
    }

    /** Names entries like [mapper], but adds an argument that auto effects never record. */
    val manualArgumentsMapper =
      BackStackEntryMapper<String> {
        SentryBackStackEntry(it, arguments = mapOf("source" to "manual"))
      }

    @Composable
    fun ManualNavEffect(
      backStack: List<String>,
      backStackEntryMapper: BackStackEntryMapper<String> = mapper,
      options: SentryNavOptions = navOptions,
    ) {
      SentryNavEffectInternal(backStack, backStackEntryMapper, options, scopes, coordinator)
    }

    /** What an auto-instrumented `NavDisplay` runs, with this fixture's mapper and SDK state. */
    @Composable
    fun AutoNavEffect(backStack: List<String>) {
      SentryNavEffectInternal(
        backStack,
        mapper,
        navOptions,
        scopes,
        coordinator,
        ContributorKind.AUTO,
      )
    }

    /** Gives [content] a View whose View tree owner, and so nav root, is [navRoot]. */
    @Composable
    fun InNavRoot(navRoot: LifecycleOwner, content: @Composable () -> Unit) {
      val context = LocalView.current.context
      val view = remember(navRoot) { View(context).apply { setViewTreeLifecycleOwner(navRoot) } }
      CompositionLocalProvider(LocalView provides view, content = content)
    }
  }

  private class ResumedOwner : LifecycleOwner {
    override val lifecycle =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }
}
