package io.sentry.compose.navigation3.internal

import android.view.View
import androidx.lifecycle.Lifecycle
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

/**
 * Covers the filter's grouping of nav effects by placement and scopes, and what's recorded when one
 * nav effect takes over from another. `NavEffectGroupTest` covers the choice between the nav
 * effects in a group.
 */
class NavEffectFilterTest {

  private class Entry(val name: String)

  private val home = Entry("Home")
  private val detail = Entry("Detail")
  private val settings = Entry("Settings")

  // region nav effects with the same placement

  @Test
  fun `records each snapshot of a placement's only nav effect`() {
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
  fun `a newly registered nav effect that takes over records its screen if the top entries differ`() {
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
  fun `a newly registered nav effect that takes over doesn't record its screen if the top entries match`() {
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
  fun `a nav effect that takes over from an unregistered one records its latest screen if the top entries differ`() {
    val fixture = Fixture.create()
    val older = fixture.registerAuto()
    val newer = fixture.registerAuto()
    newer.onBackStackChanged(snapshot(home))
    older.onBackStackChanged(snapshot(settings))
    older.onBackStackChanged(snapshot(settings, detail))

    newer.unregister()

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.breadcrumbs.last().data["from"]).isEqualTo("/Home")
    assertThat(fixture.transactions.first().isFinished).isTrue()
    assertThat(fixture.scope.transaction?.name).isEqualTo("/Detail")
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `a nav effect that takes over from an unregistered one doesn't record its screen if the top entries match`() {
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
  fun `records later snapshots of the observed nav effect after one that is ignored is unregistered`() {
    val fixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto()
    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(home))

    auto.unregister()
    val transactionAfterUnregistering = fixture.scope.transaction
    manual.onBackStackChanged(snapshot(home, detail))

    assertThat(transactionAfterUnregistering).isSameInstanceAs(fixture.transactions.first())
    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.scope.screen).isEqualTo("/Detail")
  }

  @Test
  fun `nav effects with the same placement share one registration with the nav state pipeline`() {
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

  @Test
  fun `logs the choice between nav effects with the same placement`() {
    val fixture = Fixture.create()

    fixture.registerManual()
    fixture.registerAuto()

    assertThat(fixture.filterLog).containsExactly("HomeActivity: ignoring auto nav effect")
  }

  // endregion

  // region nav effects with different placements or scopes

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
  fun `records an auto nav effect in an overlay window independently of a manual one beneath it`() {
    val fixture = Fixture.create()
    val beneath = fixture.registerManual()
    val inOverlayWindow = fixture.registerAuto(overlayRootView = mock<View>())

    beneath.onBackStackChanged(snapshot(home))
    inOverlayWindow.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home", "/Detail").inOrder()
    assertThat(fixture.filterLog).isEmpty()
  }

  @Test
  fun `records nav effects with the same placement but different scopes independently`() {
    val fixture = Fixture.create()
    val otherFixture = Fixture.create()
    val manual = fixture.registerManual()
    val auto = fixture.registerAuto(scopes = otherFixture.scopes)

    manual.onBackStackChanged(snapshot(home))
    auto.onBackStackChanged(snapshot(detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(otherFixture.recordedScreens()).containsExactly("/Detail")
  }

  // endregion

  // region unregistering

  @Test
  fun `unregistering a placement's only nav effect clears its nav data and finishes its nav transaction`() {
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
  fun `a nav effect registered after its placement's only other one was unregistered records the same screen again`() {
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
  fun `unregistering a nav effect again doesn't affect the one that took over from it`() {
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
  fun `records nothing from a nav effect that has been unregistered`() {
    val fixture = Fixture.create()
    val effect = fixture.registerManual()
    effect.onBackStackChanged(snapshot(home))
    effect.unregister()

    effect.onBackStackChanged(snapshot(home, detail))

    assertThat(fixture.recordedScreens()).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
  }

  // endregion

  private fun snapshot(
    vararg entries: Entry,
    namePrefix: String = "",
  ): BackStackSnapshot<Entry> =
    BackStackSnapshot(
      entries = entries.toList(),
      entryMapper =
        ForwardingBackStackEntryMapper {
          BackStackEntryMapper { SentryBackStackEntry(namePrefix + it.name) }
        },
      options = SentryNavOptions(),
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

    private val activityLifecycle = lifecycle()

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

    fun registerManual(lifecycle: Lifecycle = activityLifecycle) =
      Registered(NavEffectType.MANUAL, scopes, lifecycle, overlayRootView = null)

    fun registerAuto(
      lifecycle: Lifecycle = activityLifecycle,
      scopes: IScopes = this.scopes,
      overlayRootView: View? = null,
    ) = Registered(NavEffectType.AUTO, scopes, lifecycle, overlayRootView)

    /** A nav effect registered with the [filter]. */
    inner class Registered(
      type: NavEffectType,
      scopes: IScopes,
      lifecycle: Lifecycle,
      overlayRootView: View?,
    ) {
      private val id = NavEffectId(type)

      init {
        val owner = NavEffectOwner("HomeActivity", lifecycle, hostActivity = null)
        filter.register(id, NavEffectPlacement(owner, overlayRootView), scopes)
      }

      fun onBackStackChanged(snapshot: BackStackSnapshot<*>) =
        filter.onBackStackChanged(id, snapshot)

      fun unregister() = filter.unregister(id)
    }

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
