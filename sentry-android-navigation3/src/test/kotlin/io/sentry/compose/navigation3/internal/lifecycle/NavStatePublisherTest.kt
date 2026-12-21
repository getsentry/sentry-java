package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers what [NavStatePublisher] does with each event, given the selection it comes with.
 * [NavStatePipelineTest] covers [NavStatePublisher] connected to the other stages of the nav state
 * pipeline.
 */
class NavStatePublisherTest {

  private val home = TrackedActivity("HomeActivity")
  private val detail = TrackedActivity("DetailActivity")
  private val settings = TrackedActivity("SettingsActivity")

  private val homeEffect = MutableTrackedNavEffect("home#1", home)
  private val detailEffect = MutableTrackedNavEffect("detail#1", detail)
  private val settingsEffect = MutableTrackedNavEffect("settings#1", settings)

  // region registering a nav effect

  @Test
  fun `publishes a nav effect when it's registered, if it's selected`() {
    val fixture = Fixture.create()

    fixture.publisher.handle(fixture.registrationOf(homeEffect), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `publishes nothing when a nav effect is registered while no nav effect is selected`() {
    val fixture = Fixture.create()

    fixture.publisher.handle(fixture.registrationOf(homeEffect), null)

    assertThat(fixture.calls).isEmpty()
  }

  @Test
  fun `doesn't publish the published nav effect again when another nav effect is registered`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(fixture.registrationOf(detailEffect), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `switches to the newly selected nav effect when another nav effect is registered`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.register(detailEffect, selected = homeEffect)

    fixture.publisher.handle(fixture.registrationOf(settingsEffect), detailEffect)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "publish detail#1")
      .inOrder()
  }

  @Test
  fun `unpublishes the published nav effect when another nav effect is registered while no nav effect is selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(fixture.registrationOf(detailEffect), null)

    assertThat(fixture.calls).containsExactly("publish home#1", "unpublish home#1").inOrder()
  }

  // endregion

  // region other events

  @Test
  fun `publishes a registered nav effect when a later event comes with it selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.publisher.handle(NavEvent.BackStackUpdated(homeEffect), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `doesn't publish the published nav effect again when a later event comes with it still selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.BackStackUpdated(homeEffect), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `switches to the newly selected nav effect when a later event comes with it selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.register(detailEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailEffect), detailEffect)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "publish detail#1")
      .inOrder()
  }

  @Test
  fun `unpublishes the published nav effect when a later event comes with no nav effect selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.ActivityPaused(home), null)

    assertThat(fixture.calls).containsExactly("publish home#1", "unpublish home#1").inOrder()
  }

  // endregion

  // region unregistering a nav effect

  @Test
  fun `unpublishes an unregistered nav effect, then calls onUnregistered on its nav state`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "unregister home#1")
      .inOrder()
  }

  @Test
  fun `calls onUnregistered on the nav state of an unregistered nav effect that was never published`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    assertThat(fixture.calls).containsExactly("unregister home#1")
  }

  @Test
  fun `switches to the newly selected nav effect before calling onUnregistered for an unregistered nav effect`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.register(detailEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), detailEffect)

    assertThat(fixture.calls)
      .containsExactly(
        "publish home#1",
        "unpublish home#1",
        "publish detail#1",
        "unregister home#1",
      )
      .inOrder()
  }

  @Test
  fun `doesn't publish an unregistered nav effect, even if a later event comes with it selected`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)
    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    fixture.publisher.handle(NavEvent.ActivityResumed(home), homeEffect)

    assertThat(fixture.calls).containsExactly("unregister home#1")
  }

  @Test
  fun `passes the scope to onUnregistered when a nav effect is unregistered`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    assertThat(fixture.unregistered).containsExactly("home#1" to fixture.scope)
  }

  // endregion

  // region retrying the nav transaction when an activity is destroyed

  @Test
  fun `retries the published nav effect's nav transaction when another activity is destroyed`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.ActivityDestroyed(detail), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1", "retry home#1").inOrder()
  }

  @Test
  fun `doesn't retry the published nav effect's nav transaction when its own activity is destroyed`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.ActivityDestroyed(home), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `doesn't retry a nav transaction while no nav effect is published`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.publisher.handle(NavEvent.ActivityDestroyed(detail), null)

    assertThat(fixture.calls).isEmpty()
  }

  @Test
  fun `doesn't retry the published nav effect's nav transaction without a scope`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.withoutScope {
      fixture.publisher.handle(NavEvent.ActivityDestroyed(detail), homeEffect)
    }

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  // endregion

  // region no scope

  @Test
  fun `publishes a nav effect selected without a scope on the next event handled with a scope`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)
    fixture.withoutScope {
      fixture.publisher.handle(NavEvent.BackStackUpdated(homeEffect), homeEffect)
    }
    assertThat(fixture.calls).isEmpty()

    fixture.publisher.handle(NavEvent.ActivityPaused(home), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `publishes a selected nav effect registered without a scope on the next event handled with a scope`() {
    val fixture = Fixture.create()
    fixture.withoutScope { fixture.register(homeEffect, selected = homeEffect) }
    assertThat(fixture.calls).isEmpty()

    fixture.publisher.handle(NavEvent.ActivityPaused(home), homeEffect)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `unpublishes a nav effect deselected without a scope on the next event handled with a scope`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.withoutScope { fixture.publisher.handle(NavEvent.ActivityPaused(home), null) }
    assertThat(fixture.calls).containsExactly("publish home#1")

    fixture.publisher.handle(NavEvent.ActivityCreated(detail), null)

    assertThat(fixture.calls).containsExactly("publish home#1", "unpublish home#1").inOrder()
  }

  @Test
  fun `passes no scope to onUnregistered when a nav effect is unregistered without a scope`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.withoutScope {
      fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)
    }

    assertThat(fixture.unregistered).containsExactly("home#1" to null)
  }

  @Test
  fun `publishes no other nav effect when the published nav effect is unregistered without a scope`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)
    fixture.register(detailEffect, selected = detailEffect)

    fixture.withoutScope {
      fixture.publisher.handle(NavEvent.EffectUnregistered(detailEffect), homeEffect)
    }

    assertThat(fixture.calls).containsExactly("publish detail#1", "unregister detail#1").inOrder()
  }

  @Test
  fun `doesn't unpublish a nav effect unregistered without a scope when the next nav effect is published`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)
    fixture.register(detailEffect, selected = detailEffect)
    fixture.withoutScope {
      fixture.publisher.handle(NavEvent.EffectUnregistered(detailEffect), homeEffect)
    }

    fixture.publisher.handle(NavEvent.ActivityResumed(home), homeEffect)

    assertThat(fixture.calls)
      .containsExactly("publish detail#1", "unregister detail#1", "publish home#1")
      .inOrder()
  }

  // endregion

  // region a nav state whose unpublishFrom() or publishTo() throws

  @Test
  fun `publishes the newly selected nav effect even if unpublishing the published one throws`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)
    fixture.register(detailEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailEffect), detailEffect)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "publish detail#1")
      .inOrder()
    assertThat(fixture.scopeFailures).hasSize(1)
  }

  @Test
  fun `unpublishes the nav effect that replaced one whose unpublishing threw, on the next switch`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)
    fixture.register(detailEffect, selected = homeEffect)
    fixture.publisher.handle(NavEvent.BackStackUpdated(detailEffect), detailEffect)
    fixture.register(settingsEffect, selected = detailEffect)

    fixture.publisher.handle(NavEvent.BackStackUpdated(settingsEffect), settingsEffect)

    assertThat(fixture.calls)
      .containsExactly(
        "publish home#1",
        "unpublish home#1",
        "publish detail#1",
        "unpublish detail#1",
        "publish settings#1",
      )
      .inOrder()
  }

  @Test
  fun `can publish a nav effect registered while unpublishing the published nav effect threw`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)

    fixture.publisher.handle(fixture.registrationOf(detailEffect), null)
    assertThat(fixture.scopeFailures).hasSize(1)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailEffect), detailEffect)
    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "publish detail#1")
      .inOrder()
  }

  @Test
  fun `calls onUnregistered on an unregistered nav effect's nav state even if unpublishing it throws`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "unregister home#1")
      .inOrder()
  }

  @Test
  fun `calls onUnregistered for an unregistered nav effect even if publishing the newly selected one throws`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.register(detailEffect, selected = homeEffect, publishThrows = true)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), detailEffect)

    assertThat(fixture.calls)
      .containsExactly(
        "publish home#1",
        "unpublish home#1",
        "publish detail#1",
        "unregister home#1",
      )
      .inOrder()
    assertThat(fixture.scopeFailures).hasSize(1)
  }

  // endregion

  // region a configureScope() call that throws

  @Test
  fun `calls onUnregistered on an unregistered nav effect's nav state even if configureScope() throws`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)

    val thrown =
      assertFailsWith<IllegalStateException> {
        fixture.withThrowingLogger {
          fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)
        }
      }

    assertThat(thrown).isSameInstanceAs(fixture.loggerFailure)
    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "unregister home#1")
      .inOrder()
  }

  @Test
  fun `doesn't publish an unregistered nav effect again after configureScope() threw while unpublishing it`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect, unpublishThrows = true)
    assertFailsWith<IllegalStateException> {
      fixture.withThrowingLogger {
        fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)
      }
    }
    fixture.calls.clear()

    fixture.publisher.handle(NavEvent.ActivityResumed(home), homeEffect)

    assertThat(fixture.calls).isEmpty()
  }

  // endregion

  // region change lines

  @Test
  fun `logs a change line before each unpublishFrom() and publishTo() call`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)
    fixture.register(detailEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailEffect), detailEffect)

    assertThat(fixture.callsAndLoggedLines)
      .containsExactly(
        "logged: ${CHANGE_LINE_PREFIX}publish home#1 effect",
        "publish home#1",
        "logged: ${CHANGE_LINE_PREFIX}unpublish home#1 effect",
        "unpublish home#1",
        "logged: ${CHANGE_LINE_PREFIX}publish detail#1 effect",
        "publish detail#1",
      )
      .inOrder()
  }

  @Test
  fun `logs a change line before a retryTransactionPublication() call`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = homeEffect)

    fixture.publisher.handle(NavEvent.ActivityDestroyed(detail), homeEffect)

    assertThat(fixture.callsAndLoggedLines)
      .containsExactly(
        "logged: ${CHANGE_LINE_PREFIX}publish home#1 effect",
        "publish home#1",
        "logged: ${CHANGE_LINE_PREFIX}retry the nav transaction of home#1 effect " +
          "if the ui.load of DetailActivity blocked it",
        "retry home#1",
      )
      .inOrder()
  }

  @Test
  fun `logs no change line for an onUnregistered() call`() {
    val fixture = Fixture.create()
    fixture.register(homeEffect, selected = null)

    fixture.publisher.handle(NavEvent.EffectUnregistered(homeEffect), null)

    assertThat(fixture.callsAndLoggedLines).containsExactly("unregister home#1")
  }

  @Test
  fun `logs no change line while there's no scope`() {
    val fixture = Fixture.create()

    fixture.withoutScope {
      fixture.publisher.handle(fixture.registrationOf(homeEffect), homeEffect)
    }

    assertThat(fixture.callsAndLoggedLines).isEmpty()
  }

  // endregion

  private class Fixture private constructor() {

    /**
     * The calls made on the nav states of the registered nav effects, in order, e.g., `publish
     * home#1`.
     */
    val calls = mutableListOf<String>()

    /**
     * The [calls], and the lines logged in the decision log, in the order in which the calls were
     * made and the lines were logged. A logged line is recorded as `logged: <line>`.
     */
    val callsAndLoggedLines = mutableListOf<String>()

    /**
     * The [ownerName][TrackedNavEffect.ownerName] of each nav effect whose nav state
     * `onUnregistered` was called on, with the scope passed to that call.
     */
    val unregistered = mutableListOf<Pair<String, IScope?>>()

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    val publisher =
      NavStatePublisher(decisionLog = { line -> callsAndLoggedLines += "logged: ${line()}" })

    val scope: IScope = Scope(SentryOptions())

    /** The exception that `configureScope` throws during [withThrowingLogger]. */
    val loggerFailure = IllegalStateException("The host app's logger failed")

    private var providesScope = true

    private var loggerThrows = false

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    private val scopes =
      mock<IScopes>().also { scopes ->
        doAnswer {
            if (providesScope) {
              try {
                (it.arguments[0] as ScopeCallback).run(scope)
              } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
                scopeFailures += t
                if (loggerThrows) {
                  throw loggerFailure
                }
              }
            }
            null
          }
          .whenever(scopes)
          .configureScope(any())
      }

    /**
     * Handles the [registrationOf] event of [effect], with [selected] as the selected nav effect.
     */
    fun register(
      effect: TrackedNavEffect,
      selected: TrackedNavEffect?,
      unpublishThrows: Boolean = false,
      publishThrows: Boolean = false,
    ) {
      publisher.handle(registrationOf(effect, unpublishThrows, publishThrows), selected)
    }

    /**
     * The event that registers [effect] with a nav state that records the calls made on it in
     * [calls].
     */
    fun registrationOf(
      effect: TrackedNavEffect,
      unpublishThrows: Boolean = false,
      publishThrows: Boolean = false,
    ): NavEvent.EffectRegistered =
      NavEvent.EffectRegistered(
        effect = effect,
        lifecycleState = Lifecycle.State.RESUMED,
        newActivityState = null,
        navState = navState(effect.ownerName, unpublishThrows, publishThrows),
        scopes = scopes,
      )

    /** Runs [block] while `configureScope` skips its callbacks, e.g., as if the SDK is closed. */
    fun withoutScope(block: () -> Unit) {
      providesScope = false
      try {
        block()
      } finally {
        providesScope = true
      }
    }

    /**
     * Runs [block] while `configureScope` throws [loggerFailure] if its callback throws, as
     * `Scopes` does if the host app's logger throws while logging the callback's exception.
     */
    fun withThrowingLogger(block: () -> Unit) {
      loggerThrows = true
      try {
        block()
      } finally {
        loggerThrows = false
      }
    }

    private fun navState(
      name: String,
      unpublishThrows: Boolean,
      publishThrows: Boolean,
    ): IStagedNavState =
      object : IStagedNavState {
        override fun publishTo(scope: IScope) {
          record("publish $name")
          check(!publishThrows) { "A scope observer failed" }
        }

        override fun retryTransactionPublication(scope: IScope) {
          record("retry $name")
        }

        override fun unpublishFrom(scope: IScope) {
          record("unpublish $name")
          check(!unpublishThrows) { "A scope observer failed" }
        }

        override fun onUnregistered(scope: IScope?) {
          record("unregister $name")
          unregistered += name to scope
        }
      }

    private fun record(call: String) {
      calls += call
      callsAndLoggedLines += call
    }

    companion object {
      fun create(): Fixture = Fixture()
    }
  }
}
