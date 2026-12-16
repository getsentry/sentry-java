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
 * PROTOTYPE of an alternative to [NavLeaseCoordinator], to be compared with it.
 *
 * Keeps the nav state of the nav root the user is on in the scope. Every callback is handled the
 * same way: record what changed in [NavForeground], then make the scope match
 * [NavForeground.frontRoot].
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
internal class NavForegroundCoordinator(
  private val tracer: NavLeaseTracer = LoggerNavLeaseTracer,
  /**
   * The API level whose Activity callbacks to rely on. Only tests pass one other than the device's.
   */
  apiLevel: Int = Build.VERSION.SDK_INT,
) : INavCoordinator {

  private val foreground = NavForeground()
  private val registrations = mutableListOf<Registration>()

  /** The registration whose nav state is in the scope. */
  private var published: Registration? = null

  /** Weak, as this coordinator outlives the Activities. */
  private val activities = WeakHashMap<Activity, NavActivity>()

  /** The scopes last registered with, whose options say where to trace Activity events. */
  private var tracingScopes: IScopes? = null

  /** How many nav roots have registered under each name, to number them in traces. */
  private val registrationsByName = mutableMapOf<String, Int>()

  private val activityWatcher =
    NavActivityWatcher(
      onActivityCreatedOrResumed = { activity, event ->
        update("${activity.debugName} ${event.description}") {
          when (event) {
            NavActivityWatcher.ActivityEvent.CREATED ->
              foreground.onActivityCreated(activity.asNavActivity())
            NavActivityWatcher.ActivityEvent.RESUMED ->
              foreground.onActivityResumed(activity.asNavActivity())
          }
        }
      },
      // An Activity not in [activities] opened before the watcher started watching, and isn't in
      // front, so its pause or destruction changes nothing.
      onActivityPaused = { activity ->
        activities[activity]?.let { update("$it paused") { foreground.onActivityPaused(it) } }
      },
      onActivityDestroying = { activity ->
        activities[activity]?.let { update("$it destroyed") { foreground.onActivityDestroyed(it) } }
      },
      onActivityDestroyed = { activity ->
        retryNavTransactionAfter(activity)
        activities.remove(activity)
      },
      apiLevel = apiLevel,
    )

  override fun register(
    scopes: IScopes,
    rootInfo: NavRootInfo,
    publisher: INavStatePublisher,
  ): NavLeaseRegistration? {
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
    val registration = Registration(root, activity, lifecycle, publisher, scopes)

    // Only list the registration once addObserver() succeeds, so a failure can't leave behind one
    // that never observes its nav root's lifecycle.
    lifecycle.addObserver(registration)
    registrations += registration
    record("$root registered (${lifecycle.currentState}, in ${root.activity})") {
      if (activity == null) {
        foreground.onActivityCreated(root.activity)
      }
      foreground.onRootAdded(root)
      if (lifecycle.currentState == Lifecycle.State.RESUMED) {
        registration.recordResumed()
      }
    }
    return registration
  }

  /** Records [event] in [foreground] by running [block], then makes the scope match it. */
  private fun update(event: String, block: () -> Unit) {
    record(event, block)
    publishFrontRoot()
  }

  /** Records [event] in [foreground] by running [block]. */
  private fun record(event: String, block: () -> Unit) {
    block()
    tracingScopes?.let { scopes ->
      trace(scopes.options) {
        val root = foreground.frontRoot
        val activity = root?.activity ?: foreground.frontActivity
        "$event; front: ${root ?: "no nav root"} in ${activity ?: "no Activity"}"
      }
    }
  }

  /** Does nothing without a scope, so the next call catches up. */
  private fun publishFrontRoot() {
    val front = foreground.frontRoot
    val next = registrations.firstOrNull { it.root === front }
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
        it.publisher.unpublishFrom(scope)
      }
      next?.let {
        trace(it.options) { "  publish ${it.root}" }
        it.publisher.publishTo(scope)
      }
    }
  }

  /**
   * Retries the published nav root's nav transaction, in case the `ui.load` transaction of
   * [activity], which was destroyed, blocked it. The publisher decides whether to.
   */
  private fun retryNavTransactionAfter(activity: Activity) {
    val published = published ?: return
    if (published.root.activity !== activities[activity]) {
      published.withScope { scope -> published.publisher.retryTransactionPublication(scope) }
    }
  }

  /**
   * The receiver as [foreground] knows it. Catches up on an Activity whose callbacks came before
   * the watcher started watching.
   */
  private fun Activity.asNavActivity(): NavActivity =
    activities[this]
      ?: NavActivity(debugName).also {
        activities[this] = it
        foreground.onActivityCreated(it)
        if ((this as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED) {
          foreground.onActivityResumed(it)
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
    val publisher: INavStatePublisher,
    private val scopes: IScopes,
  ) : NavLeaseRegistration, LifecycleEventObserver {

    val options: SentryOptions
      get() = scopes.options

    override val hasLease: Boolean
      get() = published === this

    private val isActivityUnknown = activity == null

    /** Weak, as this registration may outlive the Activity if disposing it fails. */
    private val activityLifecycleOwner = WeakReference(activity as? LifecycleOwner)

    private var isDisposed = false

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      when (event) {
        ON_RESUME -> record("$root resumed") { recordResumed() }
        ON_PAUSE ->
          record("$root paused") {
            if (hasActivityPaused()) {
              foreground.onActivityPaused(root.activity)
            }
            foreground.onRootPaused(root)
          }
        ON_DESTROY -> {
          dispose()
          return
        }
        else -> Unit
      }

      // Not while addObserver() replays earlier events: if publishing threw, register() would leave
      // behind a registration its caller can't dispose.
      if (this in registrations) {
        publishFrontRoot()
      }
    }

    fun recordResumed() {
      // A nav root only resumes once its Activity has. The Activity's own callback is missing if
      // the Activity is unknown, or if it came just before the watcher started watching.
      if (!foreground.isResumed(root.activity)) {
        foreground.onActivityResumed(root.activity)
      }
      foreground.onRootResumed(root)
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
        publishFrontRoot()
      } else {
        update("$root ready") { foreground.onRootReady(root) }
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
          foreground.onRootRemoved(root)
          if (isActivityUnknown) {
            foreground.onActivityDestroyed(root.activity)
          }
        }
      } finally {
        registrations -= this
        if (published === this) {
          published = null
        }
        if (!withScope { scope -> publisher.onUnregistered(scope) }) {
          publisher.onUnregistered(null)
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
