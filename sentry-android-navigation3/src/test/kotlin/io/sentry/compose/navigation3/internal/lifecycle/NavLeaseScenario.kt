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
 * Then runs [block] again with an auto-instrumented effect wherever it calls
 * [NavLeaseScenario.LifecycleHandle.compose], as a build with the Sentry Android Gradle Plugin's
 * auto-instrumentation has instead of the app's own `SentryNavEffect`. If those runs differ, the
 * golden file adds them under `## SAGP`.
 *
 * Run the tests with `-Pnav3.updateGoldens` to write the transcripts to the golden files instead,
 * then review the diff. Updating fails on CI, where it would pass without checking anything.
 */
internal fun leaseScenario(name: String, description: String, block: NavLeaseScenario.() -> Unit) {
  collectedScenarioNames.get()?.let {
    it += name
    return
  }

  fun transcripts(kind: NavLeaseScenario.EffectKind) = API_LEVELS.map { apiLevel ->
    NavLeaseScenario(apiLevel, kind).apply(block).apply { finish() }.transcript
  }
  val manual = transcripts(NavLeaseScenario.EffectKind.MANUAL)
  val sagp = transcripts(NavLeaseScenario.EffectKind.AUTO)
  var transcript = "# $description\n" + byApiLevel(manual, heading = "##")
  if (sagp != manual) {
    transcript +=
      "\n## SAGP: an auto-instrumented effect wherever the scenario composes content\n" +
        byApiLevel(sagp, heading = "###")
  }
  val file = File(GOLDEN_DIRECTORY, "$name.txt")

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

/**
 * The [transcripts] of a scenario below API 29 and on API 29+: one if they agree, or each under a
 * [heading] naming its API level.
 */
private fun byApiLevel(transcripts: List<String>, heading: String): String {
  val (below29, from29) = transcripts
  return if (below29 == from29) {
    "# Same below API 29 and on API 29+.\n\n$below29"
  } else {
    "\n$heading Below API 29\n\n$below29\n$heading API 29+\n\n$from29"
  }
}

/** Relative to the module's directory, the working directory of its unit tests. */
private const val GOLDEN_DIRECTORY = "src/test/resources/nav-lease-goldens"

/** The names of the golden files in [GOLDEN_DIRECTORY], without their extension. */
internal fun goldenFileNames(): List<String> =
  File(GOLDEN_DIRECTORY).listFiles().orEmpty().filter { it.isFile }.map { it.nameWithoutExtension }

/** While set, [leaseScenario] adds its scenario's name here instead of running the scenario. */
private val collectedScenarioNames = ThreadLocal<MutableList<String>?>()

/** Runs [block] and returns the names of the scenarios it defines, without running them. */
internal fun collectScenarioNames(block: () -> Unit): List<String> {
  val names = mutableListOf<String>()
  collectedScenarioNames.set(names)
  try {
    block()
  } finally {
    collectedScenarioNames.remove()
  }
  return names
}

private const val UPDATE_GOLDENS_PROPERTY = "nav3.updateGoldens"

/** An API level below 29, before Android added `onActivityPreCreated` and its siblings. */
private const val API_LEVEL_BELOW_29 = Build.VERSION_CODES.P

/** The API levels each scenario runs at. */
private val API_LEVELS = listOf(API_LEVEL_BELOW_29, Build.VERSION_CODES.Q)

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
  /** The kind of effect [LifecycleHandle.compose] composes. */
  private val composedKind: EffectKind = EffectKind.MANUAL,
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

  /** Records what the coordinator and the gate trace, nested under the current step. */
  private val tracer = NavLeaseTracer { _, line ->
    val traced = line()
    // The coordinator and the gate indent their decisions under the event they respond to.
    lines += if (traced.startsWith(" ")) "    $traced" else "    saw $traced"
  }

  private val coordinator = NavLeaseCoordinator(apiLevel = apiLevel, tracer = tracer)

  private val gate = NavEffectGate(tracer = tracer, options = { options })

  private val application = mock<Application>()
  private val callbacks = mutableListOf<ActivityLifecycleCallbacks>()

  /** Labels of the nav roots whose nav state is published, in publication order. */
  private val published = linkedSetOf<String>()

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

  /**
   * Auto-instrumented effects whose content has composed but whose `NavDisplay` hasn't composed its
   * entries yet, by the handle whose content they're in.
   */
  private val pendingAutoEffects = linkedMapOf<LifecycleHandle, List<NavRoot>>()

  /** Effects that left the composition before their host was destroyed. */
  private val departedEffects = mutableSetOf<NavRoot>()

  /** Ends the scenario, composing the entries of any `NavDisplay` that hasn't composed them. */
  fun finish() {
    attachPendingAutoEffects(except = null)
  }

  /**
   * Attaches the auto-instrumented effects pending in handles other than [except], each handle's in
   * a step of its own, as their `NavDisplay`s compose their entries.
   */
  private fun attachPendingAutoEffects(except: LifecycleHandle?) {
    for (handle in pendingAutoEffects.keys.filter { it !== except }) {
      val effects = pendingAutoEffects.remove(handle) ?: continue
      step("${handle.name}'s NavDisplay composes its entries") { effects.forEach { it.attach() } }
    }
  }

  /** An Activity of [type], named after it, in the INITIALIZED state. */
  fun activity(type: KClass<out ScenarioActivity>): ActivityHandle = ActivityHandle(type)

  /**
   * Removes [effects] from the composition in one step described by [description], e.g., when the
   * content holding them leaves while their host stays. They're disposed in the order given, so
   * pass them in the order a device disposes them, which the device check confirms: e.g., an outer
   * `NavDisplay`'s effect before its nested one's.
   */
  fun leave(description: String, vararg effects: NavRoot) =
    step(description) {
      effects.forEach { effect ->
        departedEffects += effect
        effect.dispose()
      }
    }

  /** Runs [block] while `configureScope` skips its callbacks, e.g., as if the SDK is closed. */
  fun withoutScope(block: () -> Unit) {
    step("the SDK stops providing a scope") { providesScope = false }
    try {
      block()
    } finally {
      step("the SDK provides a scope again") { providesScope = true }
    }
  }

  /**
   * Runs [action] as a step described by [description].
   *
   * An auto-instrumented effect's `NavDisplay` composes its entries, and the effect attaches, once
   * its host's lifecycle settles, as on a device: before any step but one that moves its host,
   * [advancing], further toward RESUMED. So unlike a manual effect, it attaches outside a lifecycle
   * dispatch, its nav root's lifecycle replays its earlier events at once, and its first back stack
   * update comes after them.
   */
  private fun step(
    description: String,
    advancing: LifecycleHandle? = null,
    action: () -> Unit,
  ) {
    attachPendingAutoEffects(except = advancing)
    lines += "▶ $description"
    action()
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
     *
     * In a scenario's SAGP run, the effect is auto-instrumented instead, in a `NavDisplay` in a
     * subcomposition, as in the sample's screens, so it attaches as [step] describes.
     */
    fun compose(destination: String): NavRoot {
      val number = (registrationsByName[name] ?: 0) + 1
      registrationsByName[name] = number
      return compose(
          listOf(composedKind to "$name#$number"),
          "$name's content composes, showing $destination",
          navDisplaysSubcomposed = true,
        )
        .single()
    }

    /**
     * Composes this handle's content, which shows [destination] and has one effect of each of
     * [kinds], attached in that order, and returns the effects. See [compose] for when content
     * composes; the composition disposes its effects in reverse order, as Compose does.
     *
     * If [navDisplaysSubcomposed], each auto-instrumented effect's `NavDisplay` is in a
     * subcomposition, e.g., a `Scaffold`'s content, which composes later, as [step] describes.
     * Otherwise, it composes with the rest of the content, and its effect attaches with the manual
     * effects, in order.
     */
    fun composeWith(
      destination: String,
      vararg kinds: EffectKind,
      navDisplaysSubcomposed: Boolean = true,
    ): List<NavRoot> {
      val labeled = kinds.map { kind ->
        val key = "$name's ${kind.label}"
        val number = (registrationsByName[key] ?: 0) + 1
        registrationsByName[key] = number
        kind to if (number == 1) key else "$key $number"
      }
      val effects = kinds.joinToString(" and ") { it.description }
      return compose(
        labeled,
        "$name's content composes, showing $destination, with $effects",
        navDisplaysSubcomposed,
      )
    }

    /**
     * Adds an effect of [kind] to this handle's composed content, as when the app starts calling
     * `SentryNavEffect` or shows another `NavDisplay`, in a step described by [description], and
     * returns it.
     *
     * A recomposition runs outside any lifecycle dispatch, so unlike in the content's first
     * composition, the nav root's lifecycle replays its earlier events at once, before the effect's
     * first back stack update.
     *
     * The effect sits in the content just [before] another effect, or after all of them, which
     * decides when it's disposed with the content.
     */
    fun join(kind: EffectKind, description: String, before: NavRoot? = null): NavRoot {
      val key = "$name's ${kind.label}"
      val number = (registrationsByName[key] ?: 0) + 1
      registrationsByName[key] = number
      val effect =
        NavRoot(name, if (number == 1) key else "$key $number", lifecycle, activity, kind)
      val position = before?.let { contentEffects.indexOf(it) }?.takeIf { it >= 0 }
      contentEffects.add(position ?: contentEffects.size, effect)
      step(description) { effect.attach() }
      return effect
    }

    /** This handle's effects, in the order they sit in its content. */
    private val contentEffects = mutableListOf<NavRoot>()

    /**
     * Disposes the effects still in this handle's content, last first, as disposing a composition
     * does.
     */
    private fun disposeContent() {
      val effects = contentEffects.asReversed().filter { it !in departedEffects }
      contentEffects.clear()
      effects.forEach { it.dispose() }
    }

    /** A back stack update that each of [effects] applies, in order, as the app navigates. */
    fun navigate(effects: List<NavRoot>, destination: String) =
      step("$name navigates to $destination") { effects.forEach { it.applyBackStackUpdate() } }

    private fun compose(
      labeledKinds: List<Pair<EffectKind, String>>,
      description: String,
      navDisplaysSubcomposed: Boolean,
    ): List<NavRoot> {
      val effects = labeledKinds.map { (kind, label) ->
        NavRoot(name, label, lifecycle, activity, kind)
      }
      val (autoEffects, manualEffects) =
        effects.partition { navDisplaysSubcomposed && it.kind != EffectKind.MANUAL }
      val composition = LifecycleEventObserver { _, event ->
        when (event) {
          Lifecycle.Event.ON_CREATE -> manualEffects.forEach { it.attach() }
          Lifecycle.Event.ON_DESTROY -> {
            pendingAutoEffects.remove(this)
            disposeContent()
          }
          else -> Unit
        }
      }
      contentEffects += effects
      step(description) {
        lifecycle.addObserver(composition)
        if (autoEffects.isNotEmpty()) {
          pendingAutoEffects[this] = pendingAutoEffects[this].orEmpty() + autoEffects
        }
      }
      return effects
    }

    /**
     * Moves this handle's lifecycle to [state], as Android does, described as "Android [verb] …".
     */
    protected fun move(verb: String, state: Lifecycle.State, alongside: () -> Unit = {}) =
      step("Android $verb $name", advancing = this.takeIf { state > lifecycle.currentState }) {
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
  }

  /** A Fragment, whose lifecycle a scenario moves on its own, apart from its host Activity's. */
  inner class FragmentHandle(name: String, host: ActivityHandle) : LifecycleHandle(name) {

    private val owner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle
          get() = this@FragmentHandle.lifecycle
      }

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(owner)

    override val activity: Activity = host.activity
  }

  /** How an effect came to be in a nav root's content. */
  enum class EffectKind(val label: String, val description: String) {
    /** The host app calls `SentryNavEffect`. */
    MANUAL("manual effect", "a manual effect"),

    /** The Sentry Android Gradle Plugin's auto-instrumentation adds it to a `NavDisplay`. */
    AUTO("auto effect", "an auto-instrumented effect"),

    /**
     * Auto-instrumentation adds it to a `NavDisplay` nested in an entry of an auto-instrumented
     * `NavDisplay`, so the gate ignores it.
     */
    NESTED_AUTO("auto effect", "an auto-instrumented effect in a nested NavDisplay"),
  }

  /**
   * A `SentryNavEffect` of [kind] in a nav root's content, which records its navigation.
   *
   * Models this branch's `NavEffectGate`: a manual effect registers its presence with the gate and
   * always registers with the coordinator. An auto-instrumented effect registers with the
   * coordinator only while the gate keeps it active, as `GatedBackStackObserver` does, and applies
   * the latest back stack when it's activated.
   */
  inner class NavRoot(
    private val name: String,
    /**
     * The effect's name in steps and state lines. A lone manual effect is named like the nav root
     * the coordinator registers for it; effects composed together are named after their kind.
     */
    val label: String,
    private val lifecycle: Lifecycle,
    private val activity: Activity,
    val kind: EffectKind,
  ) : NavEffectGateListener {

    private var registration: NavLeaseRegistration? = null

    private var gateRegistration: NavEffectGateRegistration? = null

    val hasLease: Boolean
      get() = registration?.hasLease == true

    init {
      roots += this
    }

    /**
     * Attaches the effect and applies its first back stack update, as its first composition does.
     */
    fun attach() {
      when (kind) {
        EffectKind.MANUAL -> {
          gateRegistration = gate.registerManual(lifecycle, rootName = name)
          register()
        }
        EffectKind.AUTO -> gateRegistration = gate.registerAuto(lifecycle, this, rootName = name)
        EffectKind.NESTED_AUTO -> gateRegistration = gate.registerNested(lifecycle, rootName = name)
      }
    }

    private fun register() {
      registration =
        coordinator.register(scopes, NavRootInfo(lifecycle, activity, name), Publisher(label))
      registration?.onBackStackUpdate()
    }

    override fun onActivated() {
      register()
    }

    override fun onDeactivated() {
      registration?.dispose()
      registration = null
    }

    /** A back stack update, as the effect applies one when the app navigates. */
    fun navigate(destination: String) =
      step("$label navigates to $destination") { applyBackStackUpdate() }

    /** Applies a back stack update, which a dormant auto-instrumented effect only remembers. */
    fun applyBackStackUpdate() {
      registration?.onBackStackUpdate()
    }

    /** Removes the effect from the composition while its host stays, e.g., behind a condition. */
    fun leave() {
      val description =
        if (kind == EffectKind.MANUAL && label.contains('#')) "$label's effect" else label
      step("$description leaves the composition") {
        departedEffects += this
        dispose()
      }
    }

    /**
     * Disposes the effect, as disposing its composition does: its coordinator registration first,
     * then its gate registration, which may activate another effect.
     */
    fun dispose() {
      if (kind == EffectKind.MANUAL) {
        registration?.dispose()
      }
      gateRegistration?.dispose()
      gateRegistration = null
    }
  }

  /** Tracks which nav roots' nav state is published. */
  private inner class Publisher(private val label: String) : INavStatePublisher {

    override fun publishTo(scope: IScope) {
      published += label
    }

    override fun retryTransactionPublication(scope: IScope) = Unit

    override fun unpublishFrom(scope: IScope) {
      published -= label
    }

    override fun onUnregistered(scope: IScope?) = Unit
  }
}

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
