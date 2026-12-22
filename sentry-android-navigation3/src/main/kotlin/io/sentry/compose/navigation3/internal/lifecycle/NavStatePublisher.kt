package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope
import io.sentry.IScopes

/**
 * Publishes the [nav state][IStagedNavState] of the
 * [selected `SentryNavEffect`][NavEffectSelector.selectedEffect] to the Android SDK's globally
 * shared [IScope], and unpublishes any now stale nav state.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the same thread.
 */
internal class NavStatePublisher(
  /**
   * Logs each call made by this publisher to publish, unpublish, or retry a nav effect's nav state.
   *
   * **Rules of use**
   *
   * The publisher must write one "change line" to the [NavDecisionLog] for each
   * [unpublishFrom][IStagedNavState.unpublishFrom], [publishTo][IStagedNavState.publishTo], or
   * [retryTransactionPublication][IStagedNavState.retryTransactionPublication] call it makes on a
   * nav effect's nav state, in call order. The publisher must write the line before it makes the
   * call, so that the line is recorded even if the call throws.
   *
   * Each change line must begin with [CHANGE_LINE_PREFIX].
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog,
) {

  /**
   * The currently [registered][NavEventSource.register] nav effects, each with the nav state to be
   * published while the effect is selected.
   */
  private val registeredNavEffects = mutableListOf<RegisteredNavEffect>()

  /** The nav effect whose nav state is currently published on the globally shared [IScope]. */
  private var published: RegisteredNavEffect? = null

  /**
   * Handles [event] and the [selectedEffect] chosen in response to `event` (possibly unchanged from
   * the previous event).
   */
  fun handle(event: NavEvent, selectedEffect: TrackedNavEffect?) {
    when (event) {
      is NavEvent.EffectRegistered -> {
        registeredNavEffects += RegisteredNavEffect(event.effect, event.navState, event.scopes)
        publish(selectedEffect)
      }

      is NavEvent.EffectUnregistered -> {
        // publish() will throw if the host app's logger throws while configureScope logs an
        // exception. The nav effect must still be removed or the publisher would leak it.
        try {
          publish(selectedEffect)
        } finally {
          remove(event.effect)
        }
      }

      // ActivityDestroying already published the nav state selected after the destruction, so
      // there's nothing to publish. By the time this event is sent, ActivityLifecycleIntegration
      // will have removed the Activity's ui.load transaction from the scope, so the nav
      // transaction it may have blocked can now be bound.
      is NavEvent.ActivityDestroyed -> retryNavTransactionAfter(event.activity)

      is NavEvent.EffectRefused -> Unit

      is NavEvent.ActivityCreated,
      is NavEvent.ActivityResumed,
      is NavEvent.ActivityPaused,
      is NavEvent.ActivityDestroying,
      is NavEvent.EffectLifecycleChanged,
      is NavEvent.EffectLifecycleResumed,
      is NavEvent.EffectLifecyclePaused,
      is NavEvent.BackStackUpdated -> publish(selectedEffect)
    }
  }

  /**
   * Publishes the [selectedEffect]'s nav state and unpublishes the previously published state, if
   * they differ.
   *
   * No-ops if there's no scope, e.g., because `Sentry.close()` has been called. [published] then
   * remains unchanged. The next event handled while there's a scope will publish the selected nav
   * effect's nav state.
   */
  private fun publish(selectedEffect: TrackedNavEffect?) {
    val next = registeredNavEffects.firstOrNull { it.effect === selectedEffect }
    val previous = published
    if (next === previous) {
      return
    }

    // Unpublishes and publishes in separate configureScope calls, each of which catches any
    // exception thrown by the host app's scope observers. Separating the calls lets us ensure the
    // next effect's nav state will remain publishable even if the current effect's state throws
    // while being unpublished.
    val hasScope =
      (next ?: previous)?.withScope { scope ->
        // Record the next nav effect's state as published before calling into the scope. If
        // unpublishing then throws, the next call to publish() will still unpublish the next nav
        // effect's state, rather than never unpublishing it.
        published = next
        previous?.let {
          logChange { "unpublishing ${it.effect}" }
          it.navState.unpublishFrom(scope)
        }
      } == true
    if (hasScope) {
      next?.withScope { scope ->
        logChange { "publishing ${next.effect}" }
        next.navState.publishTo(scope)
      }
    }
  }

  /**
   * Retries the published nav effect's nav transaction if the destroyed [activity]'s `ui.load`
   * transaction may have blocked it.
   *
   * The published nav effect's staged nav state decides whether a retry is needed.
   */
  private fun retryNavTransactionAfter(activity: TrackedActivity) {
    val published = published ?: return
    if (published.effect.activity !== activity) {
      published.withScope { scope ->
        logChange {
          "retrying the nav transaction of ${published.effect} if the ui.load of $activity blocked it"
        }
        published.navState.retryTransactionPublication(scope)
      }
    }
  }

  /**
   * Removes [effect] from the [registeredNavEffects].
   *
   * Calls [IStagedNavState.onUnregistered] on the effect's nav state, passing `null` if there's no
   * scope.
   */
  private fun remove(effect: TrackedNavEffect) {
    val entry = registeredNavEffects.firstOrNull { it.effect === effect } ?: return
    registeredNavEffects -= entry
    if (published === entry) {
      published = null
    }
    if (!entry.withScope { scope -> entry.navState.onUnregistered(scope) }) {
      entry.navState.onUnregistered(null)
    }
  }

  /** Logs a change line, which describes a call made on a nav effect's nav state. */
  private fun logChange(line: () -> String) = decisionLog.log { CHANGE_LINE_PREFIX + line() }

  private class RegisteredNavEffect(
    val effect: TrackedNavEffect,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) {

    /** Runs [block] with the scope and returns `true`. Returns `false` if there's no scope. */
    fun withScope(block: (IScope) -> Unit): Boolean {
      var hasScope = false
      scopes.configureScope { scope ->
        hasScope = true
        block(scope)
      }
      return hasScope
    }
  }
}
