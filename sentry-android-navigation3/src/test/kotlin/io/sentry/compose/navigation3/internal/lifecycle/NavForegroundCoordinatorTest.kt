package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers what [NavForegroundCoordinator] adds to [NavForeground], i.e., missing callbacks, missing
 * scopes, and exceptions. [NavCoordinatorComparisonTest] covers whole scenarios.
 */
class NavForegroundCoordinatorTest {

  private val options = SentryOptions()
  private val scope: IScope = Scope(options)
  private var providesScope = true
  private val calls = mutableListOf<String>()
  private lateinit var callbacks: ActivityLifecycleCallbacks
  private val trace = mutableListOf<String>()
  private val coordinator = NavForegroundCoordinator(tracer = { _, line -> trace += line() })

  private val scopes =
    mock<IScopes>().also {
      whenever(it.options).thenReturn(options)
      doAnswer { call ->
          if (providesScope) {
            (call.arguments[0] as ScopeCallback).run(scope)
          }
          null
        }
        .whenever(it)
        .configureScope(any())
    }

  private val application =
    mock<Application>().also {
      doAnswer { call ->
          callbacks = call.arguments[0] as ActivityLifecycleCallbacks
          null
        }
        .whenever(it)
        .registerActivityLifecycleCallbacks(any())
    }

  @Test
  fun `a fragment keeps its nav state published in the background if its activity has no lifecycle`() {
    val activity = mock<Activity>().also { whenever(it.application).thenReturn(application) }
    val fragment = TestOwner(RESUMED)
    register("root", fragment, activity)

    callbacks.onActivityPaused(activity)
    fragment.lifecycle.currentState = STARTED
    callbacks.onActivityResumed(activity)
    fragment.lifecycle.currentState = RESUMED

    assertThat(calls).containsExactly("publish root")
  }

  @Test
  fun `a fragment covered by another activity is published again when its activity resumes`() {
    val activity = mock<Activity>().also { whenever(it.application).thenReturn(application) }
    val fragment = TestOwner(RESUMED)
    register("root", fragment, activity)

    callbacks.onActivityPaused(activity)
    fragment.lifecycle.currentState = STARTED
    callbacks.onActivityResumed(mock<Activity>())
    callbacks.onActivityResumed(activity)

    assertThat(calls).containsExactly("publish root", "unpublish root", "publish root").inOrder()
  }

  @Test
  fun `a nav root that pauses before its paused activity's callback stays published`() {
    val activityOwner = TestOwner(RESUMED)
    val navDestination = TestOwner(RESUMED)
    val activity = activity(activityOwner.lifecycle)
    register("root", navDestination, activity)

    activityOwner.lifecycle.currentState = STARTED
    navDestination.lifecycle.currentState = STARTED
    callbacks.onActivityPaused(activity)

    assertThat(calls).containsExactly("publish root")
  }

  @Test
  fun `the pause or destruction of an activity that was never in front changes nothing`() {
    val owner = TestOwner(RESUMED)
    register("root", owner, activity(owner.lifecycle))
    val unseen = mock<Activity>()

    callbacks.onActivityPaused(unseen)
    callbacks.onActivityDestroyed(unseen)

    assertThat(calls).containsExactly("publish root")
  }

  @Test
  fun `without a scope, the published nav state stays until the next event with one`() {
    val first = TestOwner(RESUMED)
    val firstRegistration = register("first", first, activity(first.lifecycle))
    val second = TestOwner(CREATED)
    val secondRegistration = register("second", second, activity(second.lifecycle), isReady = false)

    providesScope = false
    first.lifecycle.currentState = STARTED
    second.lifecycle.currentState = RESUMED
    secondRegistration.onBackStackUpdate()
    assertThat(firstRegistration.hasLease).isTrue()

    providesScope = true
    secondRegistration.onBackStackUpdate()

    assertThat(secondRegistration.hasLease).isTrue()
    assertThat(calls)
      .containsExactly("publish first", "unpublish first", "publish second")
      .inOrder()
  }

  @Test
  fun `traces activities while no nav root is registered`() {
    val owner = TestOwner(RESUMED)
    val activity = activity(owner.lifecycle)
    register("root", owner, activity).dispose()
    trace.clear()

    callbacks.onActivityDestroyed(activity)

    assertThat(trace)
      .containsExactly("${activity.debugName} destroyed; front: no nav root in no Activity")
  }

  @Test
  fun `register() - doesn't throw what unpublishing the nav root beneath throws`() {
    val first = TestOwner(RESUMED)
    register("first", first, activity(first.lifecycle), onUnpublish = { error("unpublish failed") })
    first.lifecycle.currentState = STARTED
    val second = TestOwner(RESUMED)

    val registration = register("second", second, activity(second.lifecycle), isReady = false)

    assertThrows(IllegalStateException::class.java) { registration.onBackStackUpdate() }
    assertThat(registration.hasLease).isTrue()
    second.lifecycle.currentState = DESTROYED
    assertThat(calls)
      .containsExactly("publish first", "unpublish second", "unregister second")
      .inOrder()
  }

  @Test
  fun `dispose() - unregisters a nav root whose nav state can't be unpublished`() {
    val owner = TestOwner(RESUMED)
    val registration =
      register(
        "root",
        owner,
        activity(owner.lifecycle),
        onUnpublish = { error("unpublish failed") },
      )

    assertThrows(IllegalStateException::class.java) { registration.dispose() }

    assertThat(registration.hasLease).isFalse()
    assertThat(calls).containsExactly("publish root", "unregister root").inOrder()
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  private fun activity(lifecycle: Lifecycle): Activity =
    mock<Activity>(extraInterfaces = arrayOf(LifecycleOwner::class)).also {
      whenever(it.application).thenReturn(application)
      whenever((it as LifecycleOwner).lifecycle).thenReturn(lifecycle)
    }

  private fun register(
    name: String,
    owner: TestOwner,
    activity: Activity,
    isReady: Boolean = true,
    onUnpublish: () -> Unit = { calls += "unpublish $name" },
  ): NavLeaseRegistration {
    val publisher =
      object : INavStatePublisher {
        override fun publishTo(scope: IScope) {
          calls += "publish $name"
        }

        override fun retryTransactionPublication(scope: IScope) = Unit

        override fun unpublishFrom(scope: IScope) = onUnpublish()

        override fun onUnregistered(scope: IScope?) {
          calls += "unregister $name"
        }
      }
    val info = NavRootInfo(owner.lifecycle, activity, name)
    return checkNotNull(coordinator.register(scopes, info, publisher)).also {
      if (isReady) {
        it.onBackStackUpdate()
      }
    }
  }

  private class TestOwner(initialState: Lifecycle.State) : LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply { currentState = initialState }
  }
}
