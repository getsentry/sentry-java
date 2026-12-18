package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers what [NavRootPublisher] does with each event, given the selection it comes with.
 * [NavEventSourceTest] covers the whole chain, from Android's callbacks on.
 */
class NavRootPublisherTest {

  private val fixture = Fixture()
  private val home = TrackedActivity("HomeActivity")
  private val detail = TrackedActivity("DetailActivity")
  private val homeRoot = TrackedNavRoot("home#1", home)
  private val detailRoot = TrackedNavRoot("detail#1", detail)

  @Test
  fun `doesn't publish a nav root when it's added, even if it's selected`() {
    fixture.add(homeRoot, selected = homeRoot)

    assertThat(fixture.calls).isEmpty()
  }

  @Test
  fun `publishes the selected nav root on the next event`() {
    fixture.add(homeRoot, selected = homeRoot)

    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `switches to the newly selected nav root`() {
    fixture.add(homeRoot, selected = homeRoot)
    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)
    fixture.add(detailRoot, selected = detailRoot)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailRoot), detailRoot)

    assertThat(fixture.calls)
      .containsExactly("publish home#1", "unpublish home#1", "publish detail#1")
      .inOrder()
  }

  @Test
  fun `makes a switch it skipped without a scope on the next event with one`() {
    fixture.add(homeRoot, selected = homeRoot)
    fixture.providesScope = false
    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)
    assertThat(fixture.calls).isEmpty()
    fixture.providesScope = true

    fixture.publisher.handle(NavEvent.ActivityPaused(home), homeRoot)

    assertThat(fixture.calls).containsExactly("publish home#1")
  }

  @Test
  fun `publishes the next nav root even if unpublishing the previous one throws`() {
    fixture.add(homeRoot, selected = homeRoot, unpublishThrows = true)
    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)
    fixture.add(detailRoot, selected = detailRoot)

    fixture.publisher.handle(NavEvent.BackStackUpdated(detailRoot), detailRoot)

    assertThat(fixture.calls).containsExactly("publish home#1", "publish detail#1").inOrder()
    assertThat(fixture.scopeFailures).hasSize(1)
  }

  @Test
  fun `a removed nav root is unpublished, and told it's unregistered, even if unpublishing throws`() {
    fixture.add(homeRoot, selected = homeRoot, unpublishThrows = true)
    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)

    fixture.publisher.handle(NavEvent.RootRemoved(homeRoot, isActivityUnknown = false), null)

    assertThat(fixture.calls).containsExactly("publish home#1", "unregister home#1").inOrder()
  }

  @Test
  fun `retries the published nav root's nav transaction when another activity is destroyed`() {
    fixture.add(homeRoot, selected = homeRoot)
    fixture.publisher.handle(NavEvent.BackStackUpdated(homeRoot), homeRoot)

    fixture.publisher.handle(NavEvent.ActivityDestroyed(detail), homeRoot)
    fixture.publisher.handle(NavEvent.ActivityDestroyed(home), homeRoot)

    assertThat(fixture.calls).containsExactly("publish home#1", "retry home#1").inOrder()
  }

  private class Fixture {
    val calls = mutableListOf<String>()

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    var providesScope = true

    val publisher = NavRootPublisher(log = {})

    private val scope: IScope = Scope(SentryOptions())

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    private val scopes =
      mock<IScopes>().also { scopes ->
        doAnswer {
            if (providesScope) {
              try {
                (it.arguments[0] as ScopeCallback).run(scope)
              } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
                scopeFailures += t
              }
            }
            null
          }
          .whenever(scopes)
          .configureScope(any())
      }

    fun add(root: TrackedNavRoot, selected: TrackedNavRoot?, unpublishThrows: Boolean = false) {
      publisher.handle(
        NavEvent.RootAdded(
          root = root,
          rootState = Lifecycle.State.RESUMED,
          newActivityState = null,
          navState = navState(root.toString(), unpublishThrows),
          scopes = scopes,
        ),
        selected,
      )
    }

    private fun navState(name: String, unpublishThrows: Boolean): IStagedNavState =
      object : IStagedNavState {
        override fun publishTo(scope: IScope) {
          calls += "publish $name"
        }

        override fun retryTransactionPublication(scope: IScope) {
          calls += "retry $name"
        }

        override fun unpublishFrom(scope: IScope) {
          check(!unpublishThrows) { "A scope observer failed" }
          calls += "unpublish $name"
        }

        override fun onUnregistered(scope: IScope?) {
          calls += "unregister $name"
        }
      }
  }
}
