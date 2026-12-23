package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/**
 * Checks the orders between an Activity and its Fragments that "Android ordering assumptions" in
 * this package's README lists, against the real `FragmentActivity` and `Fragment` on the test
 * classpath.
 *
 * Android doesn't document these orders, and androidx, not the platform, ensures them. If one of
 * these tests fails, e.g., after a dependency upgrade, the policy described in the README no longer
 * holds for that order.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [28, 29, 30, 35, 37])
class AndroidOrderingAssumptionsTest {

  private val application: Application = ApplicationProvider.getApplicationContext()

  private val callbacks = RecordingActivityLifecycleCallbacks()

  @Before
  fun setUp() {
    recordedEvents.clear()
    application.registerActivityLifecycleCallbacks(callbacks)
  }

  @After
  fun tearDown() {
    application.unregisterActivityLifecycleCallbacks(callbacks)
    recordedEvents.clear()
  }

  @Test
  fun `an activity pauses before its fragments do`() {
    val activityController = Robolectric.buildActivity(HostActivity::class.java).setup()
    recordedEvents.clear()

    activityController.pause()

    assertThat(recordedEvents)
      .containsAtLeast("Activity:ON_PAUSE", "Fragment:view:ON_PAUSE")
      .inOrder()
    assertThat(recordedEvents)
      .containsAtLeast("onActivityPaused", "Fragment:view:ON_PAUSE")
      .inOrder()
  }

  @Test
  fun `an activity's onActivityDestroyed callbacks run before its fragments are destroyed`() {
    val activityController = Robolectric.buildActivity(HostActivity::class.java).setup()
    activityController.pause().stop()
    recordedEvents.clear()

    activityController.destroy()

    assertThat(recordedEvents)
      .containsAtLeast("onActivityDestroyed", "Fragment:view:ON_DESTROY")
      .inOrder()
  }

  private class RecordingActivityLifecycleCallbacks : ActivityLifecycleCallbacks {

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) {
      recordedEvents += "onActivityPaused"
    }

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
      recordedEvents += "onActivityDestroyed"
    }
  }

  /** An Activity hosting one [HostedFragment], recording its own lifecycle events. */
  internal class HostActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
      super.onCreate(savedInstanceState)
      lifecycle.addObserver(recorder("Activity"))
      setContentView(FrameLayout(this).apply { id = CONTAINER_ID })
      if (savedInstanceState == null) {
        supportFragmentManager.beginTransaction().add(CONTAINER_ID, HostedFragment()).commitNow()
      }
    }

    private companion object {
      val CONTAINER_ID: Int = View.generateViewId()
    }
  }

  /**
   * A Fragment recording its view's lifecycle events, as a nav effect's lifecycle is the view's
   * lifecycle.
   */
  internal class HostedFragment : Fragment() {

    override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
    ): View = FrameLayout(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
      viewLifecycleOwner.lifecycle.addObserver(recorder("Fragment:view"))
    }
  }

  private companion object {
    /** Events recorded by the callbacks and observers, in order. */
    val recordedEvents = mutableListOf<String>()

    fun recorder(name: String) = LifecycleEventObserver { _, event ->
      recordedEvents += "$name:$event"
    }
  }
}
