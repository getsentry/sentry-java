package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Build
import android.os.Bundle
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class NavActivityWatcherTest {

  private val activity = mock<Activity>()

  @Test
  fun `watch() - registers the callbacks with the application`() {
    val fixture = Fixture.create()
    val application = fixture.application()

    fixture.watcher.watch(application)

    assertThat(fixture.callbacksOf(application)).hasSize(1)
  }

  @Test
  fun `watch() - registers the callbacks only once, even with another application`() {
    val fixture = Fixture.create()
    val first = fixture.application()
    val second = fixture.application()

    fixture.watcher.watch(first)
    fixture.watcher.watch(first)
    fixture.watcher.watch(second)

    assertThat(fixture.callbacksOf(first)).hasSize(1)
    assertThat(fixture.callbacksOf(second)).isEmpty()
  }

  @Test
  fun `on API 29+, an activity is reported created from onActivityPreCreated only`() {
    val fixture = Fixture.create(Build.VERSION_CODES.Q)
    val callbacks = fixture.watch()

    callbacks.onActivityPreCreated(activity, null)
    callbacks.onActivityCreated(activity, null)

    assertThat(fixture.reported).containsExactly("created")
  }

  @Test
  fun `below API 29, an activity is reported created from onActivityCreated`() {
    val fixture = Fixture.create(Build.VERSION_CODES.P)
    val callbacks = fixture.watch()

    callbacks.onActivityCreated(activity, null)

    assertThat(fixture.reported).containsExactly("created")
  }

  @Test
  fun `on API 29+, an activity is reported destroying, but not destroyed, from onActivityDestroyed`() {
    val fixture = Fixture.create(Build.VERSION_CODES.Q)
    val callbacks = fixture.watch()

    callbacks.onActivityDestroyed(activity)

    assertThat(fixture.reported).containsExactly("destroying")
  }

  @Test
  fun `on API 29+, an activity is reported destroyed from onActivityPostDestroyed`() {
    val fixture = Fixture.create(Build.VERSION_CODES.Q)
    val callbacks = fixture.watch()

    callbacks.onActivityPostDestroyed(activity)

    assertThat(fixture.reported).containsExactly("destroyed")
  }

  @Test
  fun `below API 29, an activity is reported destroying, then destroyed, from onActivityDestroyed`() {
    val fixture = Fixture.create(Build.VERSION_CODES.P)
    val callbacks = fixture.watch()

    callbacks.onActivityDestroyed(activity)

    assertThat(fixture.reported).containsExactly("destroying", "destroyed").inOrder()
  }

  @Test
  fun `an activity is reported resumed and paused`() {
    val fixture = Fixture.create()
    val callbacks = fixture.watch()

    callbacks.onActivityResumed(activity)
    callbacks.onActivityPaused(activity)

    assertThat(fixture.reported).containsExactly("resumed", "paused").inOrder()
  }

  @Test
  fun `an activity isn't reported started, stopped, or saving its instance state`() {
    val fixture = Fixture.create()
    val callbacks = fixture.watch()

    callbacks.onActivityStarted(activity)
    callbacks.onActivitySaveInstanceState(activity, mock<Bundle>())
    callbacks.onActivityStopped(activity)

    assertThat(fixture.reported).isEmpty()
  }

  private class Fixture private constructor(apiLevel: Int) {

    /** The Activity lifecycle events the watcher reported, e.g., "created", in order. */
    val reported = mutableListOf<String>()

    val watcher =
      NavActivityWatcher(
        onActivityCreated = { reported += "created" },
        onActivityResumed = { reported += "resumed" },
        onActivityPaused = { reported += "paused" },
        onActivityDestroying = { reported += "destroying" },
        onActivityDestroyed = { reported += "destroyed" },
        apiLevel = apiLevel,
      )

    /** The callbacks registered with each application created by [application]. */
    private val callbacksByApplication =
      mutableMapOf<Application, MutableList<ActivityLifecycleCallbacks>>()

    /** An application that keeps the callbacks registered with it. */
    fun application(): Application {
      val callbacks = mutableListOf<ActivityLifecycleCallbacks>()
      return mock<Application>().also {
        callbacksByApplication[it] = callbacks
        doAnswer { call ->
            callbacks += call.arguments[0] as ActivityLifecycleCallbacks
            null
          }
          .whenever(it)
          .registerActivityLifecycleCallbacks(any())
      }
    }

    fun callbacksOf(application: Application): List<ActivityLifecycleCallbacks> =
      checkNotNull(callbacksByApplication[application])

    /** Starts watching a new application, and returns the callbacks registered with it. */
    fun watch(): ActivityLifecycleCallbacks {
      val application = application()
      watcher.watch(application)
      return callbacksOf(application).single()
    }

    companion object {
      fun create(apiLevel: Int = Build.VERSION_CODES.Q): Fixture = Fixture(apiLevel)
    }
  }
}
