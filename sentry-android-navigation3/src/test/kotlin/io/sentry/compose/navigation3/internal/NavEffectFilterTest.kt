package io.sentry.compose.navigation3.internal

import android.view.View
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
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class NavEffectFilterTest {

  private class Entry(val name: String)

  private val home = Entry("Home")
  private val detail = Entry("Detail")
  private val settings = Entry("Settings")

  private val dialogRootView = mock<View>()
  private val upperDialogRootView = mock<View>()

  // region observing one nav effect

  @Test
  fun `records each snapshot of an owner's only nav effect`() {
    val fixture = Fixture.create()
    val effect = fixture.registerManual()

    effect.onBackStackChanged(snapshot(home))
    effect.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `records nothing from a nav effect that is ignored`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home))

    auto.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `records nothing from a nav effect once a newer one of the same type records`() {
    val fixture = Fixture.create()
    val older = fixture.registerManual()
    val newer = fixture.registerManual()
    newer.onBackStackChanged(snapshot(settings))

    older.onBackStackChanged(snapshot(home))
    older.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Settings")
    assertThat(fixture.transactions.map { it.name }).containsExactly("/Settings")
    assertThat(fixture.scope.screen).isEqualTo("/Settings")
  }

  @Test
  fun `records nav effects with different scopes independently`() {
    val fixture = Fixture.create()
    val otherFixture = Fixture.create()
    val lifecycle = fixture.lifecycle()
    val manual = fixture.registerManual(lifecycle)
    val auto = fixture.registerAuto(lifecycle, scopes = otherFixture.scopes)

    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(otherFixture.recordedScreens()).containsExactly("/Detail")
  }

  @Test
  fun `records nav effects of different owners independently`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual(fixture.lifecycle())
    val auto = fixture.registerAuto(fixture.lifecycle())

    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.filterLog).isEmpty()
  }

  @Test
  fun `unregistering an owner's only nav effect ends its record`() {
    val fixture = Fixture.create()
    val effect = fixture.registerManual()
    effect.onBackStackChanged(snapshot(home))

    effect.unregister()

    assertThat(fixture.transactions.single().isFinished).isTrue()
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
  }

  @Test
  fun `an owner whose nav effects were all unregistered starts a new record with its next one`() {
    val fixture = Fixture.create()
    val first = fixture.registerManual()
    first.onBackStackChanged(snapshot(home))
    first.unregister()

    val next = fixture.registerManual()
    next.onBackStackChanged(snapshot(home))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Home")
    assertThat(fixture.transactions.map { it.isFinished }).containsExactly(true, false).inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.last())
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `unregistering a nav effect that is ignored leaves the record alone`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))

    auto.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `unregistering a nav effect that a newer one took over from leaves the record alone`() {
    val fixture = Fixture.create()
    val older = fixture.registerManual()
    older.onBackStackChanged(snapshot(home))
    val newer = fixture.registerManual()
    newer.onBackStackChanged(snapshot(detail))

    older.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.last())
    assertThat(fixture.transactions.last().isFinished).isFalse()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `unregistering a nav effect again leaves the record of the nav effect that took over alone`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    manual.unregister()

    manual.unregister()

    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a snapshot from an unregistered nav effect isn't recorded`() {
    val fixture = Fixture.create()
    val effect = fixture.registerManual()
    effect.onBackStackChanged(snapshot(home))
    effect.unregister()

    effect.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  // endregion

  // region handovers

  @Test
  fun `a newer nav effect takes over from an older one of the same type and records its screen`() {
    val fixture = Fixture.create()
    val older = fixture.registerManual()
    older.onBackStackChanged(snapshot(home))

    val newer = fixture.registerManual()
    newer.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/Home")
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `a manual nav effect that registers after an auto nav effect takes over without recording the screen again`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))

    val manual = fixture.registerManual()
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.transactions.single().name).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a manual nav effect that took over names the next screen with its own mapper`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))
    val manual = fixture.registerManual()
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))

    auto.onBackStackChanged(snapshot(home, detail))
    manual.onBackStackChanged(snapshot(home, detail, namePrefix = "Custom"))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/CustomDetail").inOrder()
    assertThat(fixture.transactions.map { it.name })
      .containsExactly("/Home", "/CustomDetail")
      .inOrder()
  }

  @Test
  fun `the record stays as it was until a nav effect that took over reports its first snapshot`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))

    fixture.registerManual()
    auto.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `an auto nav effect takes over from an unregistered manual nav effect without recording the same screen again`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home, namePrefix = "Custom"))
    auto.onBackStackChanged(snapshot(home))

    manual.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/CustomHome")
    assertThat(fixture.scope.screen).isEqualTo("/CustomHome")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.single())
    assertThat(fixture.transactions.single().isFinished).isFalse()
  }

  @Test
  fun `a nav effect that takes over records its own latest screen if it shows another one`() {
    val fixture = Fixture.create()
    val waiting = fixture.registerAuto()
    val newest = fixture.registerAuto()
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot(settings))
    waiting.onBackStackChanged(snapshot(settings, detail))

    newest.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/Home")
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `a nav effect with an empty back stack clears the record when it takes over`() {
    val fixture = Fixture.create()
    val waiting = fixture.registerAuto()
    val newest = fixture.registerAuto()
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot())

    newest.unregister()

    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.transactions.single().isFinished).isTrue()
  }

  @Test
  fun `the options of a nav effect that takes over apply to the current screen`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))
    val options = SentryNavOptions {
      captureBackStack = false
      enableNavigationTransactions = false
    }

    val manual = fixture.registerManual()
    manual.onBackStackChanged(snapshot(home, options = options))

    assertThat(fixture.transactions.single().isFinished).isTrue()
    assertThat(fixture.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  @Test
  fun `a waiting manual nav effect takes over before a waiting auto nav effect that registered later`() {
    val fixture = Fixture.create()
    val waitingManual = fixture.registerManual()
    val waitingAuto = fixture.registerAuto()
    val newestManual = fixture.registerManual()
    newestManual.onBackStackChanged(snapshot(home))
    waitingAuto.onBackStackChanged(snapshot(detail))
    waitingManual.onBackStackChanged(snapshot(settings))

    newestManual.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Settings").inOrder()
  }

  @Test
  fun `the nav state pipeline sees one nav effect for an owner throughout its handovers`() {
    val fixture = Fixture.create()
    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))

    val manual = fixture.registerManual()
    manual.onBackStackChanged(snapshot(home))
    manual.unregister()

    val registrationLines = fixture.pipelineLog.filter { "registered" in it }
    assertThat(registrationLines).hasSize(1)
    assertThat(registrationLines.single()).startsWith("HomeActivity#1 effect registered")
    assertThat(fixture.pipelineLog.filter { "publishing" in it })
      .containsExactly("  publishing HomeActivity#1 effect")
  }

  // endregion

  // region nav effects of one Activity that record separately

  @Test
  fun `a manual nav effect in a Dialog and the one beneath it each keep their own record`() {
    val fixture = Fixture.create()
    val beneath = fixture.registerManual()
    beneath.onBackStackChanged(snapshot(home))
    val inDialog = fixture.registerManual(dialogRootView = dialogRootView)
    inDialog.onBackStackChanged(snapshot(detail))
    val screenWhileDialogIsShown = fixture.scope.screen

    inDialog.unregister()

    assertThat(screenWhileDialogIsShown).isEqualTo("/Detail")
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.first())
  }

  @Test
  fun `an auto nav effect in a Dialog and the manual one beneath it each keep their own record`() {
    val fixture = Fixture.create()
    val beneath = fixture.registerManual()
    beneath.onBackStackChanged(snapshot(home))
    val inDialog = fixture.registerAuto(dialogRootView = dialogRootView)
    inDialog.onBackStackChanged(snapshot(detail))
    val screenWhileDialogIsShown = fixture.scope.screen

    inDialog.unregister()

    assertThat(screenWhileDialogIsShown).isEqualTo("/Detail")
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.first())
  }

  @Test
  fun `manual nav effects in two Dialogs of one Activity each keep their own record`() {
    val fixture = Fixture.create()
    val inDialog = fixture.registerManual(dialogRootView = dialogRootView)
    inDialog.onBackStackChanged(snapshot(home))
    val inUpperDialog = fixture.registerManual(dialogRootView = upperDialogRootView)
    inUpperDialog.onBackStackChanged(snapshot(detail))
    val screenWhileUpperDialogIsShown = fixture.scope.screen

    inUpperDialog.unregister()

    assertThat(screenWhileUpperDialogIsShown).isEqualTo("/Detail")
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.first())
    assertThat(fixture.scope.transaction?.isFinished).isFalse()
  }

  @Test
  fun `an auto nav effect in a Dialog and the manual one in the Dialog beneath it each keep their own record`() {
    val fixture = Fixture.create()
    val manualInDialog = fixture.registerManual(dialogRootView = dialogRootView)
    manualInDialog.onBackStackChanged(snapshot(home))
    val autoInUpperDialog = fixture.registerAuto(dialogRootView = upperDialogRootView)
    autoInUpperDialog.onBackStackChanged(snapshot(detail))
    val screenWhileUpperDialogIsShown = fixture.scope.screen

    autoInUpperDialog.unregister()

    assertThat(screenWhileUpperDialogIsShown).isEqualTo("/Detail")
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.transactions.first())
    assertThat(fixture.scope.transaction?.isFinished).isFalse()
  }

  @Test
  fun `an auto nav effect is ignored beside a manual one in the same Dialog`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual(dialogRootView = dialogRootView)
    val auto = fixture.registerAuto(dialogRootView = dialogRootView)

    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isEqualTo("/Home")
  }

  // endregion

  // region destroyed owners

  @Test
  fun `a nav effect of a destroyed owner records nothing when it takes over`() {
    val fixture = Fixture.create()
    val waiting = fixture.registerAuto()
    val newest = fixture.registerAuto()
    newest.onBackStackChanged(snapshot(home))
    waiting.onBackStackChanged(snapshot(detail))
    fixture.activityLifecycle.currentState = DESTROYED

    newest.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  @Test
  fun `unregistering a destroyed owner's nav effects leaves the next owner's record alone`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))
    fixture.activityLifecycle.currentState = DESTROYED
    val recreated = fixture.registerManual(fixture.lifecycle())
    recreated.onBackStackChanged(snapshot(detail))

    manual.unregister()
    auto.unregister()

    assertThat(fixture.scope.screen).isEqualTo("/Detail")
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.transaction?.isFinished).isFalse()
  }

  // endregion

  // region decision log

  @Test
  fun `logs nothing about an owner's only nav effect`() {
    val fixture = Fixture.create()
    val effect = fixture.registerManual()

    effect.onBackStackChanged(snapshot(home))
    effect.unregister()

    assertThat(fixture.filterLog).isEmpty()
  }

  @Test
  fun `logs a nav effect that is ignored once, when it registers`() {
    val fixture = Fixture.create()
    fixture.registerManual()

    val auto = fixture.registerAuto()
    auto.onBackStackChanged(snapshot(home))
    auto.unregister()

    assertThat(fixture.filterLog).containsExactly("HomeActivity: ignoring auto nav effect")
  }

  @Test
  fun `logs each handover with the types of both nav effects`() {
    val fixture = Fixture.create()
    fixture.registerAuto()

    val manual = fixture.registerManual()
    manual.unregister()

    assertThat(fixture.filterLog)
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
    val filterLog = mutableListOf<String>()

    val filter =
      NavEffectFilter(
        pipeline = NavStatePipeline(decisionLog = { pipelineLog += it() }),
        decisionLog = { filterLog += it() },
      )

    /** Keeps the owners of the lifecycles alive, because `LifecycleRegistry` holds them weakly. */
    private val lifecycleOwners = mutableListOf<LifecycleOwner>()

    val activityLifecycle = lifecycle()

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

    fun registerManual(
      lifecycle: Lifecycle = activityLifecycle,
      dialogRootView: View? = null,
    ) = Registered(NavEffectType.MANUAL, scopes, lifecycle, dialogRootView)

    fun registerAuto(
      lifecycle: Lifecycle = activityLifecycle,
      scopes: IScopes = this.scopes,
      dialogRootView: View? = null,
    ) = Registered(NavEffectType.AUTO, scopes, lifecycle, dialogRootView)

    /** A nav effect registered with the [filter]. */
    inner class Registered(
      type: NavEffectType,
      scopes: IScopes,
      lifecycle: Lifecycle,
      dialogRootView: View?,
    ) {
      private val id = NavEffectId(type)

      init {
        filter.register(
          id,
          NavEffectPlacement(owner("HomeActivity", lifecycle), dialogRootView),
          scopes,
        )
      }

      fun onBackStackChanged(snapshot: BackStackSnapshot<*>) =
        filter.onBackStackChanged(id, snapshot)

      fun unregister() = filter.unregister(id)
    }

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
