package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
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
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class NavEffectRouterTest {

  private class Entry(val name: String)

  private val home = Entry("Home")
  private val detail = Entry("Detail")
  private val settings = Entry("Settings")

  // region choosing a candidate

  @Test
  fun `records each snapshot of an owner's only candidate`() {
    val fixture = Fixture.create()
    val connection = fixture.router.connect(fixture.manualCandidate())

    connection.onBackStackChanged(snapshot(home))
    connection.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `records nothing from a candidate that is passed over`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.manualCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home))

    auto.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `records nothing from a candidate once a newer one of the same kind records`() {
    val fixture = Fixture.create()
    val older = fixture.router.connect(fixture.manualCandidate())
    val newer = fixture.router.connect(fixture.manualCandidate())
    newer.onBackStackChanged(snapshot(settings))

    older.onBackStackChanged(snapshot(home))
    older.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Settings")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Settings")
    assertThat(fixture.scope.screen).isEqualTo("/Settings")
  }

  @Test
  fun `records candidates with different scopes independently`() {
    val fixture = Fixture.create()
    val otherFixture = Fixture.create()
    val lifecycle = fixture.lifecycle()
    val manual = fixture.router.connect(fixture.manualCandidate(lifecycle))
    val auto =
      fixture.router.connect(
        NavEffectCandidate.Auto(
          otherFixture.scopes,
          fixture.owner("HomeActivity", lifecycle),
          isInDialogWindow = false,
        ),
      )

    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(otherFixture.recordedScreens()).containsExactly("/Detail")
  }

  @Test
  fun `disposing an owner's only connection ends its record`() {
    val fixture = Fixture.create()
    val connection = fixture.router.connect(fixture.manualCandidate())
    connection.onBackStackChanged(snapshot(home))

    connection.dispose()

    assertThat(fixture.transactions.single().isFinished).isTrue()
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
  }

  @Test
  fun `disposing the connection of a candidate that is passed over leaves the record alone`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.manualCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))

    auto.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `disposing the connection of a candidate that a newer one took over from leaves the record alone`() {
    val fixture = Fixture.create()
    val older = fixture.router.connect(fixture.manualCandidate())
    older.onBackStackChanged(snapshot(home))
    val newer = fixture.router.connect(fixture.manualCandidate())
    newer.onBackStackChanged(snapshot(detail))

    older.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.last())
    assertThat(fixture.transactions.last().isFinished).isFalse()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `disposing a connection again leaves the record of the candidate that took over alone`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.manualCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    manual.dispose()

    manual.dispose()

    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a snapshot from a disposed connection isn't recorded`() {
    val fixture = Fixture.create()
    val connection = fixture.router.connect(fixture.manualCandidate())
    connection.onBackStackChanged(snapshot(home))
    connection.dispose()

    connection.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  // endregion

  // region handovers

  @Test
  fun `a newer candidate takes over from an older one of the same kind and records its screen`() {
    val fixture = Fixture.create()
    val older = fixture.router.connect(fixture.manualCandidate())
    older.onBackStackChanged(snapshot(home))

    val newer = fixture.router.connect(fixture.manualCandidate())
    newer.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/Home")
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `a manual candidate that connects after an auto candidate takes over without recording the screen again`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))

    val manual = fixture.router.connect(fixture.manualCandidate())
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.transactions.single().name).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a manual candidate that took over names the next screen with its own mapper`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))
    val manual = fixture.router.connect(fixture.manualCandidate())
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))

    auto.onBackStackChanged(snapshot(home, detail))
    manual.onBackStackChanged(snapshot(home, detail, namePrefix = "Custom"))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/CustomDetail").inOrder()
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/CustomDetail")
      .inOrder()
  }

  @Test
  fun `the record stays as it was until a candidate that took over reports its first snapshot`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))

    fixture.router.connect(fixture.manualCandidate())
    auto.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `an auto candidate takes over from a disposed manual candidate without recording the same screen again`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.manualCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))
    auto.onBackStackChanged(snapshot(home))

    manual.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/CustomHome")
    assertThat(fixture.scope.screen).isEqualTo("/CustomHome")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a candidate that takes over records its own latest screen if it shows another one`() {
    val fixture = Fixture.create()
    val waiting = fixture.router.connect(fixture.autoCandidate())
    val newest = fixture.router.connect(fixture.autoCandidate())
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot(settings))
    waiting.onBackStackChanged(snapshot(settings, detail))

    newest.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/Home")
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `a candidate with an empty back stack clears the record when it takes over`() {
    val fixture = Fixture.create()
    val waiting = fixture.router.connect(fixture.autoCandidate())
    val newest = fixture.router.connect(fixture.autoCandidate())
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot())

    newest.dispose()

    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.transactions.single().isFinished).isTrue()
  }

  @Test
  fun `the options of a candidate that takes over apply to the current screen`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))
    val options = SentryNavOptions {
      captureBackStack = false
      enableNavigationTransactions = false
    }

    val manual = fixture.router.connect(fixture.manualCandidate())
    manual.onBackStackChanged(snapshot(home, options = options))

    assertThat(fixture.transactions.single().isFinished).isTrue()
    assertThat(fixture.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `a waiting manual candidate takes over before a waiting auto candidate that connected later`() {
    val fixture = Fixture.create()
    val waitingManual = fixture.router.connect(fixture.manualCandidate())
    val waitingAuto = fixture.router.connect(fixture.autoCandidate())
    val newestManual = fixture.router.connect(fixture.manualCandidate())
    newestManual.onBackStackChanged(snapshot(home))
    waitingAuto.onBackStackChanged(snapshot(detail))
    waitingManual.onBackStackChanged(snapshot(settings))

    newestManual.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Settings").inOrder()
  }

  @Test
  fun `the nav state pipeline sees one nav effect for an owner throughout its handovers`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))

    val manual = fixture.router.connect(fixture.manualCandidate())
    manual.onBackStackChanged(snapshot(home))
    manual.dispose()

    val registrationLines = fixture.pipelineLog.filter { "registered" in it }
    assertThat(registrationLines).hasSize(1)
    assertThat(registrationLines.single()).startsWith("HomeActivity#1 effect registered")
    assertThat(fixture.pipelineLog.filter { "publishing" in it })
      .containsExactly("  publishing HomeActivity#1 effect")
  }

  // endregion

  // region candidates of one Activity that record separately

  @Test
  fun `a manual candidate in a Dialog and the one beneath it each keep their own record`() {
    val fixture = Fixture.create()
    val beneath = fixture.router.connect(fixture.manualCandidate())
    beneath.onBackStackChanged(snapshot(home))
    val inDialog = fixture.router.connect(fixture.manualCandidate(isInDialogWindow = true))
    inDialog.onBackStackChanged(snapshot(detail))
    val screenWhileDialogIsShown = fixture.scope.screen

    inDialog.dispose()

    assertThat(screenWhileDialogIsShown).isEqualTo("/Detail")
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.first())
  }

  @Test
  fun `a manual candidate with an owner inside the Activity ends the record of the Activity's auto candidate`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))

    val manual = fixture.router.connect(fixture.nav2DestinationCandidate())
    val screenBeforeFirstSnapshot = fixture.scope.screen
    manual.onBackStackChanged(snapshot(detail))

    assertThat(screenBeforeFirstSnapshot).isNull()
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `the Activity's auto candidate records its latest screen once a manual one inside the Activity is disposed`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.nav2DestinationCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home, detail))

    manual.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  // endregion

  // region destroyed owners

  @Test
  fun `a candidate of a destroyed owner records nothing when it takes over`() {
    val fixture = Fixture.create()
    val waiting = fixture.router.connect(fixture.autoCandidate())
    val newest = fixture.router.connect(fixture.autoCandidate())
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot(detail))
    fixture.activityLifecycle.currentState = DESTROYED

    newest.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  @Test
  fun `a destroyed Activity's auto candidate records nothing once a manual one inside the Activity is disposed`() {
    val fixture = Fixture.create()
    val auto = fixture.router.connect(fixture.autoCandidate())
    val manual = fixture.router.connect(fixture.nav2DestinationCandidate())
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    fixture.destinationLifecycle.currentState = DESTROYED
    fixture.activityLifecycle.currentState = DESTROYED

    manual.dispose()

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  @Test
  fun `disposing a destroyed owner's connections leaves the next owner's record alone`() {
    val fixture = Fixture.create()
    val manual = fixture.router.connect(fixture.manualCandidate())
    val auto = fixture.router.connect(fixture.autoCandidate())
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    fixture.activityLifecycle.currentState = DESTROYED
    val recreated = fixture.router.connect(fixture.manualCandidate(fixture.lifecycle()))
    recreated.onBackStackChanged(snapshot(detail))

    manual.dispose()
    auto.dispose()

    assertThat(fixture.scope.screen).isEqualTo("/Detail")
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.transaction?.isFinished).isFalse()
  }

  // endregion

  // region decision log

  @Test
  fun `logs nothing about an owner's only candidate`() {
    val fixture = Fixture.create()
    val connection = fixture.router.connect(fixture.manualCandidate())

    connection.onBackStackChanged(snapshot(home))
    connection.dispose()

    assertThat(fixture.routerLog).isEmpty()
  }

  @Test
  fun `logs a candidate that is passed over once, when it connects`() {
    val fixture = Fixture.create()
    fixture.router.connect(fixture.manualCandidate())

    val auto = fixture.router.connect(fixture.autoCandidate())
    auto.onBackStackChanged(snapshot(home))
    auto.dispose()

    assertThat(fixture.routerLog).containsExactly("HomeActivity: ignoring auto nav effect")
  }

  @Test
  fun `logs each handover with the kinds of both candidates`() {
    val fixture = Fixture.create()
    fixture.router.connect(fixture.autoCandidate())

    val manual = fixture.router.connect(fixture.manualCandidate())
    manual.dispose()

    assertThat(fixture.routerLog)
      .containsExactly(
        "HomeActivity: switching from auto nav effect to manual nav effect",
        "HomeActivity: switching from manual nav effect to auto nav effect",
      )
      .inOrder()
  }

  // endregion

  private fun snapshot(
    vararg entries: Entry,
    namePrefix: String = "",
    options: SentryNavOptions = SentryNavOptions(),
  ): BackStackSnapshot<Entry> =
    BackStackSnapshot(
      entries = entries.toList(),
      entryMapper =
        ForwardingBackStackEntryMapper {
          BackStackEntryMapper { SentryBackStackEntry(namePrefix + it.name) }
        },
      options = options,
    )

  private class Fixture private constructor() {

    private val options =
      SentryOptions().apply {
        dsn = "http://key@localhost/proj"
        setTracesSampleRate(1.0)
        idleTimeout = null
        deadlineTimeout = 0
      }

    val scope = Scope(options)
    val scopes = mock<IScopes>()

    val breadcrumbs = mutableListOf<Breadcrumb>()
    val transactions = mutableListOf<SentryTracer>()

    val pipelineLog = mutableListOf<String>()
    val routerLog = mutableListOf<String>()

    val router =
      NavEffectRouter(
        pipeline = NavStatePipeline(decisionLog = { pipelineLog += it() }),
        decisionLog = { routerLog += it() },
      )

    /** Keeps the owners of the lifecycles alive, because `LifecycleRegistry` holds them weakly. */
    private val lifecycleOwners = mutableListOf<LifecycleOwner>()

    val activityLifecycle = lifecycle()
    val destinationLifecycle = lifecycle()

    init {
      whenever(scopes.options).thenReturn(options)
      doAnswer {
          (it.arguments[0] as ScopeCallback).run(scope)
          null
        }
        .whenever(scopes)
        .configureScope(any())
      doAnswer {
          SentryTracer(
              it.arguments[0] as TransactionContext,
              scopes,
              it.arguments[1] as TransactionOptions,
            )
            .also(transactions::add)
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

    /** The screens for which a breadcrumb was recorded. */
    fun recordedScreens(): List<Any?> = breadcrumbs.map { it.data["to"] }

    fun manualCandidate(
      lifecycle: Lifecycle = activityLifecycle,
      isInDialogWindow: Boolean = false,
    ): NavEffectCandidate =
      NavEffectCandidate.Manual(
        scopes,
        owner("HomeActivity", lifecycle),
        isInDialogWindow,
        viewTreeLifecycle = lifecycle,
      )

    /**
     * The candidate for a `SentryNavEffect` in a Navigation 2 destination hosted by the Activity.
     */
    fun nav2DestinationCandidate(): NavEffectCandidate =
      NavEffectCandidate.Manual(
        scopes,
        owner("Destination", destinationLifecycle),
        isInDialogWindow = false,
        viewTreeLifecycle = activityLifecycle,
      )

    fun autoCandidate(): NavEffectCandidate =
      NavEffectCandidate.Auto(
        scopes,
        owner("HomeActivity", activityLifecycle),
        isInDialogWindow = false,
      )

    fun owner(name: String, lifecycle: Lifecycle) =
      NavEffectOwner(name, lifecycle, hostActivity = null)

    fun lifecycle(): LifecycleRegistry =
      object : LifecycleOwner {
          override val lifecycle =
            LifecycleRegistry.createUnsafe(this).apply { currentState = RESUMED }
        }
        .also(lifecycleOwners::add)
        .lifecycle

    companion object {
      fun create(): Fixture = Fixture()
    }
  }
}
