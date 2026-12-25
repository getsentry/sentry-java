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
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.NavEffectCandidate
import io.sentry.compose.navigation3.internal.NavEffectConnection
import io.sentry.compose.navigation3.internal.NavEffectRouter
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePublishingScenario.EffectKind.AUTO
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePublishingScenario.EffectKind.MANUAL
import java.io.File
import kotlin.reflect.KClass
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** A scenario whose transcript the golden file named [name] holds. */
internal class GoldenScenario(
  val name: String,
  /** What happens in the scenario, for the golden file's header. */
  private val description: String,
  /**
   * Where to find the device checks that have confirmed that Android produces the scenario's event
   * order, or why there are none (see `TESTING.md`). Also part of the golden file's header.
   */
  val deviceCheck: DeviceCheck,
  private val steps: NavStatePublishingScenario.() -> Unit,
) {

  /**
   * Runs the scenario's [steps] against a new [NavStatePipeline] and checks the transcript against
   * the golden file.
   *
   * The transcript lists each step (`▶`). Under each step, it lists the lines that the step wrote
   * to the [NavDecisionLog]: each event line (`saw`), followed by the event's change lines,
   * indented. If the step changed which nav effects are published, the transcript then lists the
   * nav effects that are published after the step (`=>`).
   *
   * A step names each Activity and Fragment without a number, as the scenario does. Every other
   * line numbers them, as the [NavDecisionLog] does.
   *
   * Runs the [steps] once below API 29 and once on API 29+, whose Activity callbacks differ. The
   * golden file holds one transcript if both runs agree, or one per API level if they don't.
   *
   * Run the tests with `-Pnav3.updateGoldens` to write the transcripts to the golden files instead,
   * then review the diff. Updating fails on CI, where it would pass without checking anything.
   */
  fun checkTranscript() {
    val transcripts = API_LEVELS.associateWith { apiLevel ->
      NavStatePublishingScenario(apiLevel).apply(steps).transcript
    }
    val below29 = transcripts.getValue(API_LEVEL_BELOW_29)
    val from29 = transcripts.getValue(Build.VERSION_CODES.Q)
    val header = "# $description\n# Device check: ${deviceCheck.headerText}"
    val transcript =
      if (below29 == from29) {
        "$header\n# Same below API 29 and on API 29+.\n\n$below29"
      } else {
        "$header\n\n$BELOW_API_29_HEADING\n\n$below29\n$API_29_HEADING\n\n$from29"
      }
    val file = goldenFile(name)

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

  override fun toString(): String = name
}

/**
 * Where to find the device checks that have confirmed that Android produces a scenario's event
 * order, or why there are none.
 */
internal sealed interface DeviceCheck {
  /** The text of the golden file's `# Device check:` line. It must be a single line. */
  val headerText: String

  /**
   * The device check record at [DEVICE_CHECK_RECORD_PATH] must hold a passing device check of each
   * transcript in the scenario's golden file. The device check script writes the record.
   */
  object Recorded : DeviceCheck {
    override val headerText: String
      get() = "recorded in ${File(DEVICE_CHECK_RECORD_PATH).name}."
  }

  /** No device check of the scenario has been recorded, for [reason], a sentence. */
  class NotChecked(private val reason: String) : DeviceCheck {
    override val headerText: String
      get() = "none. $reason"
  }
}

/**
 * The file in which the device check script records the device checks that have passed. Relative to
 * the module's directory, the working directory of its unit tests.
 */
internal const val DEVICE_CHECK_RECORD_PATH =
  "src/test/resources/nav-state-publishing-device-checks.tsv"

/** Relative to the module's directory, the working directory of its unit tests. */
private const val GOLDEN_DIRECTORY = "src/test/resources/nav-state-publishing-golden-transcripts"

private const val BELOW_API_29_HEADING = "## Below API 29"

private const val API_29_HEADING = "## API 29+"

/** The text that a transcript puts before an event line of the [NavDecisionLog]. */
internal const val TRANSCRIPT_EVENT_LINE_PREFIX = "    saw "

/**
 * The text that a transcript puts before a change line of the [NavDecisionLog], which begins with
 * [CHANGE_LINE_PREFIX] itself.
 */
internal const val TRANSCRIPT_CHANGE_LINE_INDENT = "    "

/** The names of the golden files in [GOLDEN_DIRECTORY], without their extension. */
internal fun goldenFileNames(): List<String> =
  File(GOLDEN_DIRECTORY).listFiles().orEmpty().filter { it.isFile }.map { it.nameWithoutExtension }

private fun goldenFile(name: String): File = File(GOLDEN_DIRECTORY, "$name.txt")

/** A transcript in a golden file: its [lines], and the [apiLevels] whose devices it describes. */
internal class GoldenTranscript(val apiLevels: IntRange, val lines: List<String>)

/**
 * The transcripts in the golden file named [name]: one for every API level, or one for the API
 * levels below 29 and one for API 29+.
 */
internal fun goldenTranscripts(name: String): List<GoldenTranscript> {
  val lines = goldenFile(name).readLines()
  val below29 = lines.indexOf(BELOW_API_29_HEADING)
  val from29 = lines.indexOf(API_29_HEADING)
  if (below29 == -1 && from29 == -1) {
    return listOf(GoldenTranscript(1..Int.MAX_VALUE, lines))
  }
  return listOf(
    GoldenTranscript(1 until Build.VERSION_CODES.Q, lines.subList(below29 + 1, from29)),
    GoldenTranscript(Build.VERSION_CODES.Q..Int.MAX_VALUE, lines.subList(from29 + 1, lines.size)),
  )
}

private const val UPDATE_GOLDENS_PROPERTY = "nav3.updateGoldens"

/** An API level below 29, before Android added `onActivityPreCreated` and its siblings. */
private const val API_LEVEL_BELOW_29 = Build.VERSION_CODES.P

/** The API levels each scenario runs at. */
private val API_LEVELS = listOf(API_LEVEL_BELOW_29, Build.VERSION_CODES.Q)

/**
 * A sequence of Activity, Fragment, and nav effect events run against a [NavStatePipeline].
 *
 * Each step fires one event: a lifecycle move of an Activity or Fragment, or an action of a nav
 * effect. Steps don't fire other events on their own (e.g., pausing an Activity doesn't pause its
 * Fragments), so a scenario states the order in which Android dispatches them, and the transcript
 * shows it. Where an Activity step fires both an `ActivityLifecycleCallbacks` call and a lifecycle
 * event, it fires them in the order the package README's "Android ordering assumptions" describe.
 *
 * Activity steps fire only the callbacks Android fires at [apiLevel], which [NavActivityWatcher]
 * also relies on. Below API 29, the [NavStatePipeline] hears of an Activity's creation from
 * `onActivityCreated` and its destruction from `onActivityDestroyed`; on API 29+, from
 * `onActivityPreCreated` and `onActivityPostDestroyed`.
 *
 * Destroying an Activity also destroys the Fragments it still hosts, as `FragmentActivity` does:
 * after `onActivityDestroyed` and before `onActivityPostDestroyed`. DialogFragments are destroyed
 * first, then the other Fragments, each in creation order: `FragmentManager` destroys a Fragment in
 * a container only once it has gone through all Fragments and completed their exit effects. So
 * below API 29, the [NavStatePipeline] hears of the Activity's destruction before its Fragments',
 * and on API 29+, after.
 */
internal class NavStatePublishingScenario(private val apiLevel: Int) {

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

  private val decisionLog = NavDecisionLog { line ->
    val logged = line()
    // A change line begins with CHANGE_LINE_PREFIX, which nests it under its event line.
    lines +=
      if (logged.startsWith(CHANGE_LINE_PREFIX)) {
        "$TRANSCRIPT_CHANGE_LINE_INDENT$logged"
      } else {
        "$TRANSCRIPT_EVENT_LINE_PREFIX$logged"
      }
  }

  private val pipeline = NavStatePipeline(decisionLog = decisionLog, apiLevel = apiLevel)

  /** Passes each registration to [pipeline], with a nav state that also updates [published]. */
  private val recordingPipeline =
    mock<NavStatePipeline>().also { recordingPipeline ->
      doAnswer {
          register(it.getArgument(0), it.getArgument(1), it.getArgument(2), it.getArgument(3))
        }
        .whenever(recordingPipeline)
        .register(any(), any(), any(), any())
    }

  private val router = NavEffectRouter(recordingPipeline, decisionLog)

  private val entryMapper = ForwardingBackStackEntryMapper {
    BackStackEntryMapper<String> { SentryBackStackEntry(it) }
  }
  private val navOptions = SentryNavOptions()

  private val application = mock<Application>()
  private val callbacks = mutableListOf<ActivityLifecycleCallbacks>()

  /** Labels of the nav effects whose nav state is published, in publication order. */
  private val published = linkedSetOf<String>()

  /**
   * The lifecycles of the scenario's Activities so far, and of the other owners of nav effects so
   * far, by name.
   *
   * An instance's position is its number in the decision log. That holds only while the
   * [NavStatePipeline] sees Activities of the same class in the order in which the scenario creates
   * them.
   */
  private val instancesByName = mutableMapOf<String, MutableSet<Lifecycle>>()

  /** The number of registrations so far of each owner, by the owner's lifecycle. */
  private val registrationCounts = mutableMapOf<Lifecycle, Int>()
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
    step("The SDK stops providing a scope") { providesScope = false }
    try {
      block()
    } finally {
      step("The SDK provides a scope again") { providesScope = true }
    }
  }

  private fun step(description: String, action: () -> Unit) {
    lines += "▶ $description"
    action()
    val state = describeState()
    if (state != lastState) {
      lines += "  => new $state"
      lastState = state
    }
  }

  private fun describeState(): String =
    "published state: ${published.joinToString().ifEmpty { "none" }}"

  /** The name in the decision log of the instance that has [name] and [lifecycle]. */
  private fun numberedName(name: String, lifecycle: Lifecycle): String {
    val instances = instancesByName.getOrPut(name) { linkedSetOf() }
    instances += lifecycle
    return "$name#${instances.indexOf(lifecycle) + 1}"
  }

  /**
   * Registers [owner] with the [pipeline], under the label that the decision log gives the
   * registration, e.g., `HomeActivity#1 effect`.
   */
  private fun register(
    scopes: IScopes,
    owner: NavEffectOwner,
    navState: IStagedNavState,
    isInDialogWindow: Boolean,
  ): NavEffectRegistration? {
    val number = (registrationCounts[owner.lifecycle] ?: 0) + 1
    val ownerName = numberedName(owner.name, owner.lifecycle)
    val label = if (number == 1) "$ownerName effect" else "$ownerName effect $number"

    return pipeline
      .register(scopes, owner, RecordedNavState(label, navState), isInDialogWindow)
      ?.also { registrationCounts[owner.lifecycle] = number }
  }

  /** Who added a nav effect to a scenario's content. */
  enum class EffectKind {
    /** The host app, by calling `SentryNavEffect`. */
    MANUAL,
    /** The Sentry Android Gradle Plugin, for a `NavDisplay`. */
    AUTO;

    val label: String = name.lowercase()
  }

  /** Something with a lifecycle that a scenario moves through states one step at a time. */
  abstract inner class LifecycleHandle(val name: String) {

    abstract val lifecycle: LifecycleRegistry

    /** Whether this handle's content is in a dialog window above its Activity's own window. */
    open val isInDialogWindow: Boolean = false

    /** The Activity that displays this handle's content. */
    abstract val activity: Activity

    /** This handle, as the owner of the `SentryNavEffect`s that its content calls. */
    abstract fun navEffectOwner(): NavEffectOwner

    /**
     * The handle whose lifecycle the View tree of this handle's content has. It owns the auto nav
     * effects in the content.
     */
    protected open val viewTreeHandle: LifecycleHandle
      get() = this

    open fun create() = move("creates", CREATED)

    open fun start() = move("starts", STARTED)

    open fun resume() = move("resumes", RESUMED)

    open fun pause() = move("pauses", STARTED)

    open fun stop() = move("stops", CREATED)

    open fun destroy() = move("destroys", DESTROYED)

    /**
     * Composes this handle's content, whose `SentryNavEffect` first shows [destination], and
     * returns its nav effect.
     *
     * Models how Compose composes content into a window: the composition observes the lifecycle of
     * the View tree and composes on ON_CREATE, which [LifecycleRegistry] replays to it as it's
     * added. The nav effect therefore attaches, and applies its first back stack update, while that
     * ON_CREATE is being dispatched, and `LifecycleRegistry` replays later events to the
     * [NavStatePipeline] only after that dispatch returns. Content composed before its lifecycle is
     * created composes on ON_CREATE. The composition is disposed on ON_DESTROY, which disposes the
     * nav effect.
     */
    fun compose(destination: String): ScenarioNavEffect =
      composeAll(
          "$name's content composes, showing $destination",
          listOf(navEffect(MANUAL, destination)),
        )
        .single()

    /**
     * Like [compose], but for content that has a nav effect of each of the [kinds], in that order.
     * Each of them first shows [destination].
     */
    fun composeWith(destination: String, vararg kinds: EffectKind): List<ScenarioNavEffect> {
      val effects = kinds.map { navEffect(it, destination) }
      return composeAll(
        "$name's content composes with nav effects (${effects.joinToString()}), showing $destination",
        effects,
      )
    }

    private fun composeAll(
      description: String,
      effects: List<ScenarioNavEffect>,
    ): List<ScenarioNavEffect> {
      val composition = LifecycleEventObserver { _, event ->
        when (event) {
          Lifecycle.Event.ON_CREATE -> effects.forEach { it.attach() }
          // Compose disposes effects in the reverse of the order in which it composed them.
          Lifecycle.Event.ON_DESTROY -> effects.asReversed().forEach { it.dispose() }
          else -> Unit
        }
      }
      step(description) { viewTreeHandle.lifecycle.addObserver(composition) }
      return effects
    }

    /**
     * Adds a nav effect of [kind] to this handle's content, which has already been composed, and
     * returns it. The scenario must remove it with [leave] before it destroys this handle.
     */
    fun join(kind: EffectKind, destination: String): ScenarioNavEffect {
      val effect = navEffect(kind, destination)
      step("Nav effects ($effect) join $name's content, showing $destination") {
        effect.attach()
      }
      return effect
    }

    /**
     * Navigates the back stack that all of [effects], nav effects in this handle's content,
     * observe. They're updated in the order given, which must be the order they were composed in.
     */
    fun navigate(effects: List<ScenarioNavEffect>, destination: String) =
      step(
        "The back stack of $name's nav effects (${effects.joinToString()}) navigates to $destination",
      ) {
        effects.forEach { it.update(destination) }
      }

    /** Removes [effects] from this handle's content in one frame, disposing them in this order. */
    fun leave(vararg effects: ScenarioNavEffect) =
      step("Nav effects (${effects.joinToString()}) leave $name's content") {
        effects.forEach { it.dispose() }
      }

    private val effectCountByKind = mutableMapOf<EffectKind, Int>()

    private fun navEffect(kind: EffectKind, destination: String): ScenarioNavEffect {
      val number = (effectCountByKind[kind] ?: 0) + 1
      effectCountByKind[kind] = number
      val label = if (number == 1) kind.label else "${kind.label} $number"
      val viewTreeOwner = viewTreeHandle.navEffectOwner()
      val candidate =
        when (kind) {
          MANUAL ->
            NavEffectCandidate.Manual(
              scopes,
              navEffectOwner(),
              isInDialogWindow,
              viewTreeLifecycle = viewTreeOwner.lifecycle,
            )
          AUTO -> NavEffectCandidate.Auto(scopes, viewTreeOwner, viewTreeHandle.isInDialogWindow)
        }
      return ScenarioNavEffect(candidate, destination, label)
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
   * An Activity whose `ActivityLifecycleCallbacks` reach the [NavStatePipeline]'s
   * [NavActivityWatcher].
   */
  inner class ActivityHandle(type: KClass<out ScenarioActivity>) :
    LifecycleHandle(type.java.simpleName) {

    override val activity: ScenarioActivity = Mockito.mock(type.java)

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(activity)

    init {
      whenever(activity.application).thenReturn(application)
      whenever(activity.lifecycle).thenReturn(lifecycle)
      numberedName(name, lifecycle)
    }

    /**
     * An owner named by [NavEffectOwner]'s secondary constructor, as the owner of an Activity's
     * `SentryNavEffect` is.
     */
    override fun navEffectOwner(): NavEffectOwner =
      NavEffectOwner(lifecycleOwner = activity, hostActivity = activity)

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
          // Stable, so that the Fragments of each kind stay in creation order.
          .sortedByDescending { it.isInDialogWindow }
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

    /** A Navigation 2 destination named [name] in this Activity's content, INITIALIZED. */
    fun nav2Destination(name: String): Nav2DestinationHandle = Nav2DestinationHandle(name, this)

    /**
     * Shows a Compose `Dialog` from this Activity's content. The `Dialog`'s content has a nav
     * effect of [kind] that shows [destination], and has the Activity's lifecycle.
     */
    fun showComposeDialog(destination: String, kind: EffectKind = MANUAL): ScenarioNavEffect {
      val owner = NavEffectOwner(activity, activity, isInDialogWindow = true)
      val candidate =
        when (kind) {
          MANUAL -> NavEffectCandidate.Manual(scopes, owner, isInDialogWindow = true, lifecycle)
          AUTO -> NavEffectCandidate.Auto(scopes, owner, isInDialogWindow = true)
        }
      val effect = ScenarioNavEffect(candidate, destination, "${kind.label} in Dialog")
      step("$name's content shows a Dialog with a nav effect, showing $destination") {
        // Compose composes the Dialog's content while it adds its own lifecycle observer.
        lifecycle.addObserver(
          LifecycleEventObserver { _, event ->
            when (event) {
              Lifecycle.Event.ON_CREATE -> effect.attach()
              Lifecycle.Event.ON_DESTROY -> effect.dispose()
              else -> Unit
            }
          },
        )
      }
      return effect
    }
  }

  /**
   * A Navigation 2 destination. It provides its own `LocalLifecycleOwner` to its content, whose
   * View tree has the lifecycle of the [host].
   */
  inner class Nav2DestinationHandle(name: String, private val host: ActivityHandle) :
    LifecycleHandle(name) {

    private val backStackEntry =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle
          get() = this@Nav2DestinationHandle.lifecycle
      }

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(backStackEntry)

    override val activity: Activity = host.activity

    override val viewTreeHandle: LifecycleHandle
      get() = host

    override fun navEffectOwner(): NavEffectOwner = NavEffectOwner(name, lifecycle, activity)
  }

  /** A Fragment, whose lifecycle a scenario moves on its own, apart from its host Activity's. */
  inner class FragmentHandle(
    name: String,
    host: ActivityHandle,
    override val isInDialogWindow: Boolean = false,
  ) : LifecycleHandle(name) {

    /**
     * The `LifecycleOwner` of this Fragment's view, kept here because [lifecycle] holds it weakly.
     */
    private val viewLifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle
          get() = this@FragmentHandle.lifecycle
      }

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(viewLifecycleOwner)

    override val activity: Activity = host.activity

    /**
     * An owner named after this Fragment, e.g., `PickerDialog`, so that a transcript tells the
     * scenario's Fragments apart. [NavEffectOwner]'s secondary constructor would name each Fragment
     * `Fragment` or `Dialog`.
     */
    override fun navEffectOwner(): NavEffectOwner = NavEffectOwner(name, lifecycle, activity)
  }

  /** A nav effect, which records the navigation of the content that calls it. */
  inner class ScenarioNavEffect(
    private val candidate: NavEffectCandidate,
    private val destination: String,
    /** Tells this nav effect apart from the others in the same content, e.g., `auto 2`. */
    private val label: String,
  ) {

    private var connection: NavEffectConnection? = null

    /**
     * Attaches the nav effect and applies its first back stack update, as its first composition
     * does.
     */
    fun attach() {
      connection = router.connect(candidate)
      update(destination)
    }

    /** A back stack update, as the nav effect applies one when the app navigates. */
    fun navigate(destination: String) =
      step("${candidate.owner.name}'s effect navigates to $destination") { update(destination) }

    /**
     * Removes the nav effect from the composition while its owner stays, e.g., behind a condition.
     */
    fun leave() = step("${candidate.owner.name}'s effect leaves the composition") { dispose() }

    /** Disposes the nav effect, as disposing its composition does. */
    fun dispose() {
      connection?.dispose()
    }

    /** Applies a back stack update without starting a step. */
    fun update(destination: String) {
      connection?.onBackStackChanged(
        BackStackSnapshot(listOf(destination), entryMapper, navOptions),
      )
    }

    override fun toString(): String = label
  }

  /** Passes each call to [delegate], and tracks which nav effects' nav state is published. */
  private inner class RecordedNavState(
    private val label: String,
    private val delegate: IStagedNavState,
  ) : IStagedNavState by delegate {

    override fun publishTo(scope: IScope) {
      published += label
      delegate.publishTo(scope)
    }

    override fun unpublishFrom(scope: IScope) {
      published -= label
      delegate.unpublishFrom(scope)
    }
  }
}

/**
 * Base class of the Activities scenarios mock, named after their class in the decision log. Its
 * lifecycle is stubbed with the scenario's [LifecycleRegistry].
 */
internal abstract class ScenarioActivity : Activity(), LifecycleOwner {
  override val lifecycle: Lifecycle
    get() = error("Stubbed by NavStatePublishingScenario")
}

// The device check app (sentry-android-integration-tests/nav3-device-check-app) has an Activity
// with each of these names, so that a device's decision log names Activities as the transcripts do.

internal class HomeActivity : ScenarioActivity()

internal class DetailActivity : ScenarioActivity()

internal class TranslucentDetailActivity : ScenarioActivity()

internal class SettingsActivity : ScenarioActivity()

internal class PagerActivity : ScenarioActivity()
