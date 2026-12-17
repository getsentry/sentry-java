package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.Event.ON_DESTROY
import androidx.lifecycle.Lifecycle.Event.ON_PAUSE
import androidx.lifecycle.Lifecycle.Event.ON_RESUME
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Publishes the nav state of the [selected nav root][NavRootSelector.selectedRoot] to the [IScope]
 * shared by default across the entire Sentry Android SDK.
 *
 * Every callback is handled the same way: record what changed in [NavRootSelector], then make the
 * scope match [NavRootSelector.selectedRoot], which holds the policy. See the package README for
 * what it is and why.
 *
 * Here's how it fits between the `SentryNavEffect`s and the scope:
 * ```text
 *    Activity callbacks         nav root's Lifecycle             NavScopes
 *     (every Activity)         (Activity or Fragment)     (one per SentryNavEffect)
 *            │                           │                            │
 *            ▼                           │ ON_RESUME,                 │ register(),
 *  ┌────────────────────┐                │ ON_PAUSE,                  │ onBackStackUpdate(),
 *  │ NavActivityWatcher │                │ ON_DESTROY                 │ dispose()
 *  │ (hides API level   │                │                            │
 *  │  differences)      │                │                            │
 *  └─────────┬──────────┘                │                            │
 *            │ created, resumed,         │                            │
 *            │ paused, destroyed         │                            │
 *            └───────────────────────────┼────────────────────────────┘
 *                                        ▼
 *                   ┌────────────────────────────────────────┐              ┌────────────────────┐
 *                   │            NavRootPublisher            │ records ────▶│  NavRootSelector   │
 *                   │                                        │              │                    │
 *                   │ For every event:                       │◀──── reads ──│ Activity and nav   │
 *                   │ 1. record it in NavRootSelector        │ selectedRoot │ root facts; picks  │
 *                   │ 2. trace it                            │              │ selectedRoot       │
 *                   │ 3. if selectedRoot changed, unpublish  │              └────────────────────┘
 *                   │    the old one and publish the new one │              ┌────────────────────┐
 *                   │                                        │ traces ─────▶│   NavRootTracer    │
 *                   └────────────────────┬───────────────────┘              └────────────────────┘
 *                                        │ publishTo, unpublishFrom,
 *                                        │ retryTransactionPublication
 *                                        ▼
 *                   ┌────────────────────────────────────────┐
 *                   │            IStagedNavState             │
 *                   │  (one per nav root, inside NavScopes)  │
 *                   └────────────────────┬───────────────────┘
 *                                        │ sets or clears its
 *                                        │ nav state in the scope
 *                       ┌────────────────┴───────────────────┐
 *                       ▼                                    ▼
 *              ┌──────────────────┐               ┌──────────────────────┐
 *              │  StagedNavData   │               │ StagedNavTransaction │
 *              │ screen, context  │               │ request, transaction │
 *              └────────┬─────────┘               └──────────┬───────────┘
 *                       └────────────────┬───────────────────┘
 *                                        ▼
 *                                  shared IScope
 * ```
 *
 * **Exceptions**
 *
 * Publishing calls the host app's scope observers, which can throw anything. That propagates to the
 * caller. What changed is recorded first, so the next callback is handled as usual.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers should confine their access to the same thread.
 */
internal class NavRootPublisher(
  private val tracer: NavRootTracer = LoggerNavRootTracer,
  /**
   * The API level whose Activity callbacks to rely on. Only tests pass one other than the device's.
   */
  apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private val selector = NavRootSelector()
  private val registrations = mutableListOf<Registration>()

  /** The registration whose nav state is in the scope. */
  private var published: Registration? = null

  /** Weak, as this publisher outlives the Activities. */
  private val activities = WeakHashMap<Activity, NavActivity>()

  /** The scopes last registered with, whose options say where to trace Activity events. */
  private var tracingScopes: IScopes? = null

  /** How many nav roots have registered under each name, to number them in traces. */
  private val registrationsByName = mutableMapOf<String, Int>()

  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreated = { activity ->
        update("${activity.debugName} created") {
          selector.onActivityCreated(activity.asNavActivity())
        }
      },
      onActivityResumed = { activity ->
        update("${activity.debugName} resumed") {
          selector.onActivityResumed(activity.asNavActivity())
        }
      },
      // An Activity not in [activities] opened before the watcher started watching, and isn't
      // selected, so its pause or destruction changes nothing.
      onActivityPaused = { activity ->
        activities[activity]?.let { update("$it paused") { selector.onActivityPaused(it) } }
      },
      onActivityDestroying = { activity ->
        activities[activity]?.let { update("$it destroyed") { selector.onActivityDestroyed(it) } }
      },
      onActivityDestroyed = { activity ->
        retryNavTransactionAfter(activity)
        activities.remove(activity)
      },
      apiLevel = apiLevel,
    )

  /**
   * Registers the nav root [rootInfo] describes until it's disposed or its lifecycle is destroyed.
   *
   * Returns `null` if the lifecycle is already destroyed.
   */
  fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    navState: IStagedNavState,
  ): NavRootRegistration? {
    val lifecycle = rootInfo.lifecycle
    val activity = rootInfo.activity
    val name = rootInfo.name ?: "NavRoot"
    tracingScopes = scopes

    if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
      trace(scopes.options) { "$name not registered (its lifecycle is already destroyed)" }
      return null
    }

    activity?.application?.let { activityWatcher.watch(it) }

    val number = (registrationsByName[name] ?: 0) + 1
    registrationsByName[name] = number
    val root =
      NavRoot(
        name = "$name#$number",
        activity =
          activity?.asNavActivity() ?: NavActivity("the unknown Activity of $name#$number"),
        // Without a known Activity, the nav root's own lifecycle stands in for its Activity's.
        isActivity = activity == null || (activity as? LifecycleOwner)?.lifecycle === lifecycle,
        isInDialogWindow = rootInfo.isInDialogWindow,
      )
    val registration = Registration(root, activity, lifecycle, navState, scopes)

    // Only list the registration once addObserver() succeeds, so a failure can't leave behind one
    // that never observes its nav root's lifecycle.
    lifecycle.addObserver(registration)
    registrations += registration
    record("$root registered (${lifecycle.currentState}, in ${root.activity})") {
      if (activity == null) {
        selector.onActivityCreated(root.activity)
      }
      selector.onRootAdded(root)
      if (lifecycle.currentState == Lifecycle.State.RESUMED) {
        registration.recordResumed()
      }
    }
    return registration
  }

  /** Records [event] in [selector] by running [block], then makes the scope match it. */
  private fun update(event: String, block: () -> Unit) {
    record(event, block)
    publishSelectedRoot()
  }

  /** Records [event] in [selector] by running [block]. */
  private fun record(event: String, block: () -> Unit) {
    block()
    tracingScopes?.let { scopes ->
      trace(scopes.options) {
        val root = selector.selectedRoot
        val activity = root?.activity ?: selector.selectedActivity
        "$event; selected: ${root ?: "no nav root"} in ${activity ?: "no Activity"}"
      }
    }
  }

  /** Does nothing without a scope, so the next call catches up. */
  private fun publishSelectedRoot() {
    val selected = selector.selectedRoot
    val next = registrations.firstOrNull { it.root === selected }
    val previous = published
    if (next === previous) {
      return
    }

    (next ?: previous)?.withScope { scope ->
      // Record the switch before calling into the scope. If unpublishing then throws, the next
      // switch still unpublishes the next nav root's state, rather than never unpublishing it.
      published = next
      previous?.let {
        trace(it.options) { "  unpublish ${it.root}" }
        it.navState.unpublishFrom(scope)
      }
      next?.let {
        trace(it.options) { "  publish ${it.root}" }
        it.navState.publishTo(scope)
      }
    }
  }

  /**
   * Retries the published nav root's nav transaction, in case the `ui.load` transaction of
   * [activity], which was destroyed, blocked it. Its staged nav state decides whether to.
   */
  private fun retryNavTransactionAfter(activity: Activity) {
    val published = published ?: return
    if (published.root.activity !== activities[activity]) {
      published.withScope { scope ->
        trace(published.options) {
          "  retry the nav transaction of ${published.root} if the ui.load of " +
            "${activity.debugName} blocked it"
        }
        published.navState.retryTransactionPublication(scope)
      }
    }
  }

  /**
   * The receiver as [selector] knows it. Catches up on an Activity whose callbacks came before the
   * watcher started watching.
   */
  private fun Activity.asNavActivity(): NavActivity =
    activities[this]
      ?: NavActivity(debugName).also {
        activities[this] = it
        selector.onActivityCreated(it)
        if ((this as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
          selector.onActivityResumed(it)
        }
      }

  /**
   * Traces the line [line] builds, with [options].
   *
   * Ignores what tracing throws: the trace calls the host app's logger, which must not keep nav
   * state from being published.
   */
  @Suppress("TooGenericExceptionCaught")
  private fun trace(options: SentryOptions, line: () -> String) {
    try {
      tracer.trace(options, line)
    } catch (t: Throwable) {
      ExceptionUtils.rethrowIfFatal(t)
    }
  }

  /** Reports the lifecycle of [root] until it's disposed. */
  private inner class Registration(
    val root: NavRoot,
    activity: Activity?,
    private val lifecycle: Lifecycle,
    val navState: IStagedNavState,
    private val scopes: IScopes,
  ) : NavRootRegistration, LifecycleEventObserver {

    val options: SentryOptions
      get() = scopes.options

    override val isPublished: Boolean
      get() = published === this

    private val isActivityUnknown = activity == null

    /** Weak, as this registration may outlive the Activity if disposing it fails. */
    private val activityLifecycleOwner = WeakReference(activity as? LifecycleOwner)

    private var isDisposed = false

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      // While addObserver() replays earlier events, register() is still running, and records the
      // lifecycle's state itself. (If publishing threw here, its caller couldn't dispose this.)
      if (this !in registrations) {
        return
      }
      when (event) {
        ON_RESUME -> record("$root resumed") { recordResumed() }
        ON_PAUSE ->
          record("$root paused") {
            if (hasActivityPaused()) {
              selector.onActivityPaused(root.activity)
            }
            selector.onRootPaused(root)
          }
        ON_DESTROY -> {
          dispose()
          return
        }
        else -> Unit
      }
      publishSelectedRoot()
    }

    fun recordResumed() {
      // A nav root only resumes once its Activity has. The Activity's own callback is missing if
      // the Activity is unknown, or if it came just before the watcher started watching.
      if (!selector.isResumed(root.activity)) {
        selector.onActivityResumed(root.activity)
      }
      selector.onRootResumed(root)
    }

    /**
     * Whether the Activity paused along with this nav root. Its own callback is missing if it's
     * unknown, and comes later than this nav root's if their lifecycles are linked, e.g., if the
     * nav root is in a Nav2 destination.
     */
    private fun hasActivityPaused(): Boolean {
      val state = activityLifecycleOwner.get()?.lifecycle?.currentState
      return isActivityUnknown || (state != null && state != Lifecycle.State.RESUMED)
    }

    override fun onBackStackUpdate() {
      if (isDisposed) {
        return
      }
      if (root.isReady) {
        publishSelectedRoot()
      } else {
        update("$root ready") { selector.onRootReady(root) }
      }
    }

    override fun dispose() {
      if (isDisposed) {
        return
      }
      isDisposed = true
      lifecycle.removeObserver(this)

      try {
        update("$root left") {
          selector.onRootRemoved(root)
          if (isActivityUnknown) {
            selector.onActivityDestroyed(root.activity)
          }
        }
      } finally {
        registrations -= this
        if (published === this) {
          published = null
        }
        if (!withScope { scope -> navState.onUnregistered(scope) }) {
          navState.onUnregistered(null)
        }
      }
    }

    /** Runs [block] with the scope and returns `true`, or returns `false` if there's no scope. */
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

/**
 * A nav root's registration with a [NavRootPublisher], from [NavRootPublisher.register] until it's
 * [disposed][dispose] or the nav root's lifecycle is destroyed.
 */
internal interface NavRootRegistration {

  /** Whether the nav root's nav state is in the scope. */
  val isPublished: Boolean

  /** Must be called before each back stack update. The first one gives the nav root nav state. */
  fun onBackStackUpdate()

  /**
   * Unregisters the nav root and unpublishes its nav state. Calls [IStagedNavState.onUnregistered]
   * even if unpublishing throws. Repeated calls do nothing.
   */
  fun dispose()
}

/**
 * A nav root's staged nav state, which can be published to the [IScope] it shares with other nav
 * roots.
 */
internal interface IStagedNavState {

  /** Publishes the nav root's staged nav state to [scope]. */
  fun publishTo(scope: IScope)

  /**
   * Retries a nav transaction blocked by an Activity's `ui.load`, subject to
   * [StagedNavTransaction.retryPublishIfBlocked]. Leaves other published nav state alone.
   */
  fun retryTransactionPublication(scope: IScope)

  /** Removes published nav state from [scope], keeping it to be published again later. */
  fun unpublishFrom(scope: IScope)

  /** Called after unregistering, with the affected [scope] or `null` if none was available. */
  fun onUnregistered(scope: IScope?)
}
