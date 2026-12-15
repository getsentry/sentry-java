package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertWithMessage
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import java.io.File
import kotlin.reflect.KClass
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Runs [block] as a scenario against a new [NavLeaseCoordinator] and checks its transcript against
 * the golden file named [name].
 *
 * The transcript lists each step (`▶`). Under each, it nests what the coordinator saw (`saw`), with
 * the decisions it made about the lease nested under that (see [NavLeaseTracer]), and the
 * leaseholder and published nav state whenever they change (`=`).
 *
 * Runs [block] once below API 29 and once on API 29+, whose Activity callbacks differ. The golden
 * file holds one transcript if both runs agree, or one per API level if they don't.
 *
 * Run the tests with `-Pnav3.updateGoldens` to write the transcripts to the golden files instead,
 * then review the diff. Updating fails on CI, where it would pass without checking anything.
 */
internal fun leaseScenario(name: String, description: String, block: NavLeaseScenario.() -> Unit) {
  collectedScenarios.get()?.let {
    it += CollectedScenario(name, block)
    return
  }

  val transcripts = API_LEVELS.associateWith { apiLevel ->
    NavLeaseScenario(apiLevel).apply(block).transcript
  }
  val below29 = transcripts.getValue(API_LEVEL_BELOW_29)
  val from29 = transcripts.getValue(Build.VERSION_CODES.Q)
  val transcript =
    if (below29 == from29) {
      "# $description\n# Same below API 29 and on API 29+.\n\n$below29"
    } else {
      "# $description\n\n## Below API 29\n\n$below29\n## API 29+\n\n$from29"
    }
  val file = File(GOLDEN_DIRECTORY, "$name.txt")

  checkGolden(file, transcript)
}

/** Checks that [file] holds [transcript], or writes it there when updating the golden files. */
internal fun checkGolden(file: File, transcript: String) {
  if (System.getProperty(UPDATE_GOLDENS_PROPERTY).toBoolean()) {
    check(System.getenv("CI") == null) {
      "-P$UPDATE_GOLDENS_PROPERTY rewrites the golden files instead of checking them, so CI " +
        "must not set it."
    }
    file.parentFile.mkdirs()
    file.writeText(transcript)
    return
  }

  check(file.exists()) {
    "No golden file at ${file.path}. Run the tests with -P$UPDATE_GOLDENS_PROPERTY to create it."
  }
  assertWithMessage(
      "The transcript differs from ${file.path}. If the change is intended, run the tests with " +
        "-P$UPDATE_GOLDENS_PROPERTY and review the diff.",
    )
    .that(transcript)
    .isEqualTo(file.readText())
}

/** Relative to the module's directory, the working directory of its unit tests. */
private const val GOLDEN_DIRECTORY = "src/test/resources/nav-lease-goldens"

/** The names of the golden files in [GOLDEN_DIRECTORY], without their extension. */
internal fun goldenFileNames(): List<String> =
  File(GOLDEN_DIRECTORY).listFiles().orEmpty().filter { it.isFile }.map { it.nameWithoutExtension }

internal class CollectedScenario(val name: String, val block: NavLeaseScenario.() -> Unit)

/** While set, [leaseScenario] adds its scenario here instead of running it. */
private val collectedScenarios = ThreadLocal<MutableList<CollectedScenario>?>()

/** Returns the scenarios [NavLeaseGoldenTest] defines, without running them. */
internal fun collectScenarios(): List<CollectedScenario> {
  val scenarios = mutableListOf<CollectedScenario>()
  collectedScenarios.set(scenarios)
  try {
    val tests = NavLeaseGoldenTest()
    NavLeaseGoldenTest::class
      .java
      .declaredMethods
      .filter { it.isAnnotationPresent(Test::class.java) }
      .forEach { it.invoke(tests) }
  } finally {
    collectedScenarios.remove()
  }
  return scenarios
}

private const val UPDATE_GOLDENS_PROPERTY = "nav3.updateGoldens"

/** An API level below 29, before Android added `onActivityPreCreated` and its siblings. */
private const val API_LEVEL_BELOW_29 = Build.VERSION_CODES.P

/** The API levels each scenario runs at. */
internal val API_LEVELS = listOf(API_LEVEL_BELOW_29, Build.VERSION_CODES.Q)

/**
 * A sequence of Activity, Fragment, and nav root events run against a [NavLeaseCoordinator].
 *
 * Each step fires one event: a lifecycle move of an Activity or Fragment, or an action of a nav
 * root's effect. Steps don't fire other events on their own (e.g., pausing an Activity doesn't
 * pause its Fragments), so a scenario states the order in which Android dispatches them, and the
 * transcript shows it. Where an Activity step fires both an `ActivityLifecycleCallbacks` call and a
 * lifecycle event, it fires them in the order the package README's "Android ordering assumptions"
 * describe.
 *
 * Activity steps fire only the callbacks Android fires at [apiLevel], which the coordinator also
 * relies on. Below API 29, the coordinator hears of an Activity's creation from `onActivityCreated`
 * and its destruction from `onActivityDestroyed`; on API 29+, from `onActivityPreCreated` and
 * `onActivityPostDestroyed`.
 *
 * Destroying an Activity also destroys the Fragments it still hosts, as `FragmentActivity` does:
 * after `onActivityDestroyed` and before `onActivityPostDestroyed`, most recently created first. So
 * below API 29, the coordinator hears of the Activity's destruction before its Fragments', and on
 * API 29+, after.
 */
internal class NavLeaseScenario(
  private val apiLevel: Int,
  newCoordinator: (NavLeaseTracer, apiLevel: Int) -> INavCoordinator = ::NavLeaseCoordinator,
) {

  private val isApi29OrAbove: Boolean
    get() = apiLevel >= Build.VERSION_CODES.Q

  private val lines = mutableListOf<String>()

  /** Whether [scopes] runs `configureScope` callbacks; when false, it skips them. */
  private var providesScope = true

  private val options = SentryOptions()
  private val scope: IScope = Scope(options)

  private val scopes =
    mock<IScopes>().also { scopes ->
      whenever(scopes.options).thenReturn(options)
      doAnswer {
          if (providesScope) {
            (it.arguments[0] as ScopeCallback).run(scope)
          }
          null
        }
        .whenever(scopes)
        .configureScope(any())
    }

  private val coordinator =
    newCoordinator(
      NavLeaseTracer { _, line ->
        val traced = line()
        // The coordinator indents its decisions under the event they respond to.
        lines += if (traced.startsWith(" ")) "    $traced" else "    saw $traced"
      },
      apiLevel,
    )

  private val application = mock<Application>()
  private val callbacks = mutableListOf<ActivityLifecycleCallbacks>()

  /** Labels of the nav roots whose nav state is published, in publication order. */
  private val published = linkedSetOf<String>()

  /** What each step did to the scope, for comparing coordinators. */
  val outcomes = mutableListOf<StepOutcome>()

  private val publisherCalls = mutableListOf<String>()

  private val roots = mutableListOf<NavRoot>()
  private val registrationsByName = mutableMapOf<String, Int>()
  private var lastState = describeState()

  init {
    doAnswer {
        callbacks += it.arguments[0] as ActivityLifecycleCallbacks
        null
      }
      .whenever(application)
      .registerActivityLifecycleCallbacks(any())
  }

  val transcript: String
    get() = lines.joinToString(separator = "\n", postfix = "\n")

  /** An Activity of [type], named after it, in the INITIALIZED state. */
  fun activity(type: KClass<out ScenarioActivity>): ActivityHandle = ActivityHandle(type)

  /** Runs [block] while `configureScope` skips its callbacks, e.g., as if the SDK is closed. */
  fun withoutScope(block: () -> Unit) {
    step("the SDK stops providing a scope") { providesScope = false }
    try {
      block()
    } finally {
      step("the SDK provides a scope again") { providesScope = true }
    }
  }

  private fun step(description: String, action: () -> Unit) {
    lines += "▶ $description"
    publisherCalls.clear()
    action()
    outcomes += StepOutcome(description, publisherCalls.toList(), published.toList())
    val state = describeState()
    if (state != lastState) {
      lines += "    = $state"
      lastState = state
    }
  }

  private fun describeState(): String {
    val holder = roots.firstOrNull { it.hasLease }?.label ?: "none"
    val publishedLabels = published.joinToString().ifEmpty { "none" }
    return "lease: $holder; published: $publishedLabels"
  }

  /** Something with a lifecycle that a scenario moves through states one step at a time. */
  abstract inner class LifecycleHandle(val name: String) {

    abstract val lifecycle: LifecycleRegistry

    /** The Activity that displays this handle's content. */
    abstract val activity: Activity

    /** Whether this handle's content is in a dialog window above [activity]'s own window. */
    open val isInDialogWindow: Boolean = false

    open fun create() = move("creates", CREATED)

    open fun start() = move("starts", STARTED)

    open fun resume() = move("resumes", RESUMED)

    open fun pause() = move("pauses", STARTED)

    open fun stop() = move("stops", CREATED)

    open fun destroy() = move("destroys", DESTROYED)

    /**
     * Composes this handle's content, whose `SentryNavEffect` first shows [destination], and
     * returns its nav root.
     *
     * Models how Compose composes content into a window: the composition observes this handle's
     * lifecycle and composes on ON_CREATE, which [LifecycleRegistry] replays to it as it's added.
     * The effect therefore attaches, and applies its first back stack update, while that ON_CREATE
     * is being dispatched, and `LifecycleRegistry` replays later events to the coordinator only
     * after it returns. Content composed before its lifecycle is created composes on ON_CREATE. The
     * composition is disposed on ON_DESTROY, which disposes the effect.
     */
    fun compose(destination: String): NavRoot {
      val root = NavRoot(name, lifecycle, activity, isInDialogWindow)
      val composition = LifecycleEventObserver { _, event ->
        when (event) {
          Lifecycle.Event.ON_CREATE -> root.attach()
          Lifecycle.Event.ON_DESTROY -> root.dispose()
          else -> Unit
        }
      }
      step("$name's content composes, showing $destination") {
        lifecycle.addObserver(composition)
      }
      return root
    }

    /**
     * Moves this handle's lifecycle to [state], as Android does, described as "Android [verb] …".
     */
    protected fun move(verb: String, state: Lifecycle.State, alongside: () -> Unit = {}) =
      step("Android $verb $name") {
        alongside()
        lifecycle.currentState = state
      }
  }

  /**
   * An Activity whose `ActivityLifecycleCallbacks` reach the coordinator's [NavActivityWatcher].
   */
  inner class ActivityHandle(type: KClass<out ScenarioActivity>) :
    LifecycleHandle(type.java.simpleName) {

    private val owner: ScenarioActivity = Mockito.mock(type.java)

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(owner)

    override val activity: Activity = owner

    init {
      whenever(owner.application).thenReturn(application)
      whenever(owner.lifecycle).thenReturn(lifecycle)
    }

    /** Pre-created (API 29+) and created callbacks, then ON_CREATE. */
    override fun create() =
      move("creates", CREATED) {
        if (isApi29OrAbove) {
          callbacks.toList().forEach { it.onActivityPreCreated(activity, null) }
        }
        callbacks.toList().forEach { it.onActivityCreated(activity, null) }
      }

    /** Resumed callbacks, then ON_RESUME. */
    override fun resume() =
      move("resumes", RESUMED) { callbacks.toList().forEach { it.onActivityResumed(activity) } }

    /** ON_PAUSE, then paused callbacks. */
    override fun pause() =
      step("Android pauses $name") {
        lifecycle.currentState = STARTED
        callbacks.toList().forEach { it.onActivityPaused(activity) }
      }

    /**
     * ON_DESTROY, then destroyed callbacks, then the destruction of the Fragments this Activity
     * still hosts, then post-destroyed (API 29+) callbacks.
     */
    override fun destroy() =
      step("Android destroys $name") {
        lifecycle.currentState = DESTROYED
        callbacks.toList().forEach { it.onActivityDestroyed(activity) }
        fragments
          .asReversed()
          .filter { it.lifecycle.currentState.isAtLeast(CREATED) }
          .forEach { it.lifecycle.currentState = DESTROYED }
        if (isApi29OrAbove) {
          callbacks.toList().forEach { it.onActivityPostDestroyed(activity) }
        }
      }

    /** The Fragments this Activity hosts, in creation order. */
    private val fragments = mutableListOf<FragmentHandle>()

    /** A Fragment named [name] that this Activity hosts, in the INITIALIZED state. */
    fun fragment(name: String): FragmentHandle = FragmentHandle(name, this).also { fragments += it }

    /** Like [fragment], but for a `DialogFragment`, whose content is in a dialog window. */
    fun dialogFragment(name: String): FragmentHandle =
      FragmentHandle(name, this, isInDialogWindow = true).also { fragments += it }
  }

  /** A Fragment, whose lifecycle a scenario moves on its own, apart from its host Activity's. */
  inner class FragmentHandle(
    name: String,
    host: ActivityHandle,
    override val isInDialogWindow: Boolean = false,
  ) : LifecycleHandle(name) {

    private val owner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle
          get() = this@FragmentHandle.lifecycle
      }

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(owner)

    override val activity: Activity = host.activity
  }

  /** A nav root and the `SentryNavEffect` in its content, which records its navigation. */
  inner class NavRoot(
    private val name: String,
    private val lifecycle: Lifecycle,
    private val activity: Activity,
    private val isInDialogWindow: Boolean,
  ) {

    val label: String

    private var registration: NavLeaseRegistration? = null

    val hasLease: Boolean
      get() = registration?.hasLease == true

    init {
      val number = (registrationsByName[name] ?: 0) + 1
      registrationsByName[name] = number
      label = "$name#$number"
      roots += this
    }

    /**
     * Attaches the effect and applies its first back stack update, as its first composition does.
     */
    fun attach() {
      registration =
        coordinator.register(
          scopes,
          NavRootInfo(lifecycle, activity, name, isInDialogWindow),
          Publisher(label),
        )
      registration?.onBackStackUpdate()
    }

    /** A back stack update, as the effect applies one when the app navigates. */
    fun navigate(destination: String) =
      step("$label navigates to $destination") { registration?.onBackStackUpdate() }

    /** Removes the effect from the composition while its host stays, e.g., behind a condition. */
    fun leave() = step("$label's effect leaves the composition") { dispose() }

    /** Disposes the effect, as disposing its composition does. */
    fun dispose() {
      registration?.dispose()
    }
  }

  /** Tracks which nav roots' nav state is published. */
  private inner class Publisher(private val label: String) : INavStatePublisher {

    override fun publishTo(scope: IScope) {
      published += label
      publisherCalls += "publish $label"
    }

    override fun retryTransactionPublication(scope: IScope) {
      publisherCalls += "retry $label"
    }

    override fun unpublishFrom(scope: IScope) {
      published -= label
      publisherCalls += "unpublish $label"
    }

    override fun onUnregistered(scope: IScope?) = Unit
  }
}

/** What [step] of a scenario did: the [calls] to publishers, and what was [published] after it. */
internal data class StepOutcome(
  val step: String,
  val calls: List<String>,
  val published: List<String>,
)

/**
 * Base class of the Activities scenarios mock, named after their class in traces. Its lifecycle is
 * stubbed with the scenario's [LifecycleRegistry].
 */
internal abstract class ScenarioActivity : Activity(), LifecycleOwner {
  override val lifecycle: Lifecycle
    get() = error("Stubbed by NavLeaseScenario")
}

internal class HomeActivity : ScenarioActivity()

internal class DetailActivity : ScenarioActivity()

internal class SettingsActivity : ScenarioActivity()

internal class PagerActivity : ScenarioActivity()
