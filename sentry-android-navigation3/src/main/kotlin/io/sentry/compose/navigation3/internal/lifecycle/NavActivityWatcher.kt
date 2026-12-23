package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Build
import android.os.Bundle

/**
 * Watches every Activity of the host application and reports the Activity lifecycle events that
 * [NavEventSource] acts on. Lets `NavEventSource` remain agnostic about Activity lifecycle
 * differences across API levels.
 *
 * **Creation and destruction events**
 *
 * This watcher reports each Activity's creation as early as Android allows, and each Activity's
 * destruction as late as Android allows. For the reason, see "`ui.load` transactions" in the
 * package README.
 *
 * - On API 29+, [onActivityCreated] is called from `onActivityPreCreated`, before any callback's
 *   `onActivityCreated`, and [onActivityDestroyed] from `onActivityPostDestroyed`, after every
 *   callback's `onActivityDestroyed`.
 *
 * - Below API 29, [onActivityCreated] and [onActivityDestroyed] are called from `onActivityCreated`
 *   and `onActivityDestroyed`, after the same callbacks of every callback set registered before the
 *   watcher's. That includes `ActivityLifecycleIntegration`'s, which are registered during
 *   `SentryAndroid.init`, unless the SDK is initialized again after the watcher starts watching.
 *
 * **Android ordering assumptions**
 *
 * This watcher relies on the following callback orders, which Android doesn't document but AOSP has
 * historically upheld:
 *
 * - `Application` calls `ActivityLifecycleCallbacks` in registration order. Below API 29,
 *   `ActivityLifecycleIntegration`'s callbacks run before this class's, provided the SDK is
 *   initialized before this class starts [watching][watch].
 *
 * - On API 29+, every `onActivityPreCreated` callback runs before any `onActivityCreated` callback,
 *   and every `onActivityDestroyed` callback before any `onActivityPostDestroyed` callback.
 *
 * **Lifetime**
 *
 * The callbacks are registered at most once per watcher and never unregistered. Like
 * `defaultBackStackInputRouter`, whose [NavStatePipeline] owns the watcher used in practice,
 * they're meant to live as long as the process.
 */
internal class NavActivityWatcher(
  private val onActivityCreated: (activity: Activity) -> Unit,
  private val onActivityResumed: (activity: Activity) -> Unit,
  /** Called before the Activity's Fragments pause. */
  private val onActivityPaused: (activity: Activity) -> Unit,
  /** Called before the Activity's Fragments are destroyed, and before [onActivityDestroyed]. */
  private val onActivityDestroying: (activity: Activity) -> Unit,
  private val onActivityDestroyed: (activity: Activity) -> Unit,
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  private val apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private var isWatching = false

  /** Starts watching the Activities of [application]. No-ops if already watching. */
  fun watch(application: Application) {
    if (isWatching) {
      return
    }
    isWatching = true
    application.registerActivityLifecycleCallbacks(ForwardingActivityLifecycleCallbacks())
  }

  private inner class ForwardingActivityLifecycleCallbacks : ActivityLifecycleCallbacks {

    // Only called on API 29+, before any callback's onActivityCreated.
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
      this@NavActivityWatcher.onActivityCreated(activity)
    }

    // Covers API levels below 29, which don't call onActivityPreCreated. This callback runs after
    // ActivityLifecycleIntegration's onActivityCreated, because ActivityLifecycleIntegration
    // registers its callbacks first, during SentryAndroid.init().
    //
    // By the time this callback runs, ActivityLifecycleIntegration will have already tried to bind
    // the Activity's ui.load transaction. If the scope held a transaction at that point, such as a
    // nav effect's nav transaction, the ui.load transaction won't have been bound, and
    // ActivityLifecycleIntegration won't try again. This is a known limitation (see "`ui.load`
    // transactions" in the package README).
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
      if (apiLevel < Build.VERSION_CODES.Q) {
        this@NavActivityWatcher.onActivityCreated(activity)
      }
    }

    override fun onActivityResumed(activity: Activity) {
      this@NavActivityWatcher.onActivityResumed(activity)
    }

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) {
      this@NavActivityWatcher.onActivityPaused(activity)
    }

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    // Covers API levels below 29, which don't call onActivityPostDestroyed.
    override fun onActivityDestroyed(activity: Activity) {
      onActivityDestroying(activity)
      if (apiLevel < Build.VERSION_CODES.Q) {
        this@NavActivityWatcher.onActivityDestroyed(activity)
      }
    }

    // Only called on API 29+, after every callback's onActivityDestroyed.
    override fun onActivityPostDestroyed(activity: Activity) {
      this@NavActivityWatcher.onActivityDestroyed(activity)
    }
  }
}
