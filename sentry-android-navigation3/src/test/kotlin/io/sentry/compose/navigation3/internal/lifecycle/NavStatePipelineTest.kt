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
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import kotlin.random.Random
import kotlin.reflect.KClass
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers what the stages of [NavStatePipeline] do once they're connected: that the event of each
 * kind of signal reaches [NavEffectSelector] and then [NavStatePublisher], along with the nav
 * effect selected after the event, and what the nav state pipeline does when an Activity's
 * callbacks are late or missing, when there's no scope, and when a nav state throws.
 *
 * Each stage's own suite covers what that stage decides, and this suite doesn't repeat it:
 * [NavEventSourceTest] covers the event that each signal is converted into, [NavEffectSelectorTest]
 * covers the selection policy, and [NavStatePublisherTest] covers the calls made on a nav effect's
 * nav state. [NavStatePublishingGoldenTest] covers whole scenarios that an app flow produces.
 */
@Suppress("LargeClass")
class NavStatePipelineTest {

  // region registering a nav effect and its back stack updates

  @Test
  fun `a nav effect in a created activity is published on its first back stack update`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(CREATED))

    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `a nav effect isn't published before its first back stack update`() {
    val fixture = Fixture.create()
    val home = fixture.activity(CREATED)
    val registration = fixture.register("home", home)

    home.start()
    home.resume()

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).isEmpty()
  }

  /**
   * `NavScopes` relies on this: publishing starts the nav transaction deferred until then, which
   * must not coincide with a back stack update that starts one of its own.
   */
  @Test
  fun `a later back stack update doesn't publish a nav effect that isn't selected`() {
    val fixture = Fixture.create()
    val pager = fixture.activity(RESUMED)
    val page = fixture.registerReady("page", pager, fixture.owner(RESUMED))
    val preloaded = fixture.registerReady("preloaded", pager, fixture.owner(STARTED))
    pager.pause()

    preloaded.onBackStackUpdate()

    assertThat(page.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish page")
  }

  @Test
  fun `register() - returns no registration for a destroyed lifecycle and logs the refusal`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(DESTROYED)

    val registration =
      fixture.pipeline.register(
        fixture.scopes,
        NavEffectOwner("ListFragment", owner.lifecycle, hostActivity = null).toPlacement(),
        fixture.navState("effect"),
      )

    assertThat(registration).isNull()
    assertThat(fixture.loggedLines)
      .containsExactly(
        "ListFragment#1 effect not registered (owner already destroyed); " +
          "selected: none (no selected Activity)",
      )
  }

  // endregion

  // region moving between activities

  @Test
  fun `going back switches to the returning activity's nav effect in that activity's resumed callback`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeEffect = fixture.registerReady("home", home)
    home.pause()
    val detail = fixture.activity(RESUMED)
    fixture.registerReady("detail", detail)
    home.stop()
    detail.pause()
    fixture.calls.clear()

    // Android calls onActivityResumed before it dispatches ON_RESUME to the Activity's lifecycle.
    fixture.callbacks.single().onActivityResumed(home.activity)

    assertThat(homeEffect.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("unpublish detail", "publish home").inOrder()
  }

  // endregion

  // region an activity whose callbacks are late or missing

  /** As for a nav effect whose View tree has a LifecycleOwner that follows its Activity's. */
  @Test
  fun `a nav effect that pauses before its paused activity's pause callback stays published`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val destination = fixture.owner(RESUMED)
    fixture.registerReady("destination", home, destination)

    home.pause(beforeCallback = { destination.lifecycle.currentState = STARTED })

    assertThat(fixture.calls).containsExactly("publish destination")
  }

  @Test
  fun `a nav effect in an activity that isn't a LifecycleOwner is published on its first back stack update`() {
    val fixture = Fixture.create()
    val registration =
      fixture.register("list", fixture.activityWithoutLifecycle(), fixture.owner(STARTED))

    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isTrue()
  }

  @Test
  fun `a nav effect in an activity that isn't a LifecycleOwner stays published in the background and back`() {
    val fixture = Fixture.create()
    val home = fixture.activityWithoutLifecycle()
    val list = fixture.owner(RESUMED)
    fixture.register("list", home, list).onBackStackUpdate()

    fixture.callbacks.single().onActivityPaused(home)
    list.lifecycle.currentState = STARTED
    fixture.callbacks.single().onActivityResumed(home)
    list.lifecycle.currentState = RESUMED

    assertThat(fixture.calls).containsExactly("publish list")
  }

  @Test
  fun `destroying an activity that no event has reported retries the published nav effect's nav transaction`() {
    val fixture = Fixture.create()
    // The nav state pipeline isn't watching Activities yet, so no event reports this Activity.
    val closing = fixture.activity(STARTED)
    fixture.registerReady("home", fixture.activity(RESUMED))
    fixture.calls.clear()

    closing.destroy()

    assertThat(fixture.calls).containsExactly("retry home")
  }

  // endregion

  // region a nav effect in an unknown activity

  @Test
  fun `a nav effect in an unknown activity stays published while it pauses and resumes`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(CREATED)
    val registration = fixture.registerInUnknownActivity("effect", owner)
    registration.onBackStackUpdate()

    owner.lifecycle.currentState = RESUMED
    owner.lifecycle.currentState = CREATED
    owner.lifecycle.currentState = RESUMED

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish effect")
  }

  @Test
  fun `a nav effect in an unknown activity is unpublished when it pauses while another activity is resumed`() {
    val fixture = Fixture.create()
    // NavStatePipeline starts watching Activities only once a nav effect in a known Activity has
    // been registered.
    fixture.register("settings", fixture.activity(CREATED))
    fixture.activity(RESUMED)
    val owner = fixture.owner(RESUMED)
    val registration = fixture.registerInUnknownActivity("effect", owner)
    registration.onBackStackUpdate()

    owner.lifecycle.currentState = STARTED

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish effect", "unpublish effect").inOrder()
  }

  @Test
  fun `a nav effect in an unknown activity is published when it resumes while another activity is resumed`() {
    val fixture = Fixture.create()
    // NavStatePipeline starts watching Activities only once a nav effect in a known Activity has
    // been registered.
    fixture.register("settings", fixture.activity(CREATED))
    fixture.activity(RESUMED)
    val owner = fixture.owner(RESUMED)
    val registration = fixture.registerInUnknownActivity("effect", owner)
    registration.onBackStackUpdate()
    owner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly("publish effect", "unpublish effect", "publish effect")
      .inOrder()
  }

  @Test
  fun `registering a resumed nav effect in an unknown activity unpublishes a paused one in another unknown activity`() {
    val fixture = Fixture.create()
    val first = fixture.owner(RESUMED)
    val firstEffect = fixture.registerInUnknownActivity("first", first)
    firstEffect.onBackStackUpdate()
    first.lifecycle.currentState = STARTED

    // The registration is the first report of the second nav effect's Activity, which becomes the
    // selected Activity before any nav effect in it has had a back stack update.
    fixture.registerInUnknownActivity("second", fixture.owner(RESUMED))

    assertThat(firstEffect.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish first", "unpublish first").inOrder()
  }

  @Test
  fun `a nav effect in a created activity is published after a resumed one in an unknown activity is unregistered`() {
    val fixture = Fixture.create()
    fixture.registerInUnknownActivity("unregistered", fixture.owner(RESUMED)).dispose()
    val registration = fixture.register("home", fixture.activity(CREATED))

    // If the stand-in of the unregistered nav effect's Activity still counted as a resumed
    // Activity, the created Activity wouldn't be selected, and its nav effect wouldn't be
    // published.
    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isTrue()
  }

  // endregion

  // region no scope

  @Test
  fun `a nav effect selected while there's no scope is published on the next event with a scope`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(RESUMED))

    fixture.withoutScope { registration.onBackStackUpdate() }
    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).isEmpty()

    registration.onBackStackUpdate()
    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  // endregion

  // region unregistering a nav effect

  @Test
  fun `dispose() - unpublishes the nav effect, then calls onUnregistered on its nav state`() {
    val fixture = Fixture.create()
    val registration = fixture.registerReady("home", fixture.activity(RESUMED))

    registration.dispose()

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls)
      .containsExactly("publish home", "unpublish home", "unregister home")
      .inOrder()
    assertThat(fixture.unregistered).containsExactly("home" to fixture.scope)
  }

  @Test
  fun `a nav effect whose lifecycle is destroyed is unpublished, then onUnregistered is called on its nav state`() {
    val fixture = Fixture.create()
    val list = fixture.owner(RESUMED)
    val registration = fixture.registerReady("list", fixture.activity(RESUMED), list)

    list.lifecycle.currentState = DESTROYED

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls)
      .containsExactly("publish list", "unpublish list", "unregister list")
      .inOrder()
    assertThat(fixture.unregistered).containsExactly("list" to fixture.scope)
  }

  @Test
  fun `dispose() - calls onUnregistered on a nav effect's nav state even if unpublishing it throws`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    val registration =
      fixture.registerReady("home", fixture.activity(RESUMED), onUnpublish = { throw failure })

    registration.dispose()

    assertThat(fixture.scopeFailures).containsExactly(failure)
    assertThat(fixture.unregistered).containsExactly("home" to fixture.scope)
  }

  // endregion

  // region random sequences of signals

  @Test
  fun `no sequence of signals throws to the host app`() {
    for (apiLevel in RANDOM_API_LEVELS) {
      for (seed in 0 until RANDOM_RUNS) {
        val hostApp = RandomHostApp(Fixture.create(apiLevel), seed)

        repeat(RANDOM_STEPS) {
          try {
            hostApp.step()
          } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
            throw AssertionError("Handling a signal threw at API level $apiLevel, $hostApp", t)
          }
        }
      }
    }
  }

  @Test
  fun `in any sequence of signals, at most one nav state is published, and only a registered nav effect's`() {
    for (apiLevel in RANDOM_API_LEVELS) {
      for (seed in 0 until RANDOM_RUNS) {
        val hostApp = RandomHostApp(Fixture.create(apiLevel), seed)

        repeat(RANDOM_STEPS) {
          hostApp.step()

          val published = hostApp.navStates.filter { it.isPublished }
          assertWithMessage("API level %s, %s", apiLevel, hostApp).that(published.size).isAtMost(1)
          assertWithMessage("API level %s, %s", apiLevel, hostApp)
            .that(hostApp.registeredNavStates)
            .containsAtLeastElementsIn(published)
        }
      }
    }
  }

  // endregion

  /** The owner of a lifecycle that a test moves by setting [LifecycleRegistry.currentState]. */
  private class TestOwner(initialState: Lifecycle.State) : LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply {
        if (initialState == DESTROYED) {
          // A lifecycle must be created before it can be destroyed.
          currentState = CREATED
        }
        currentState = initialState
      }
  }

  /**
   * An Activity whose moves call [callbacks] as Android would at [apiLevel]: see "Android ordering
   * assumptions" in the package README.
   */
  private class TestActivity(
    type: KClass<out ScenarioActivity>,
    application: Application,
    private val callbacks: List<ActivityLifecycleCallbacks>,
    private val apiLevel: Int,
  ) : LifecycleOwner {

    val activity: ScenarioActivity = Mockito.mock(type.java)

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)

    init {
      whenever(activity.application).thenReturn(application)
      whenever(activity.lifecycle).thenReturn(lifecycle)
    }

    fun create() {
      if (apiLevel >= Build.VERSION_CODES.Q) {
        callbacks.forEach { it.onActivityPreCreated(activity, null) }
      }
      callbacks.forEach { it.onActivityCreated(activity, null) }
      lifecycle.currentState = CREATED
    }

    fun start() {
      lifecycle.currentState = STARTED
    }

    fun resume() {
      callbacks.forEach { it.onActivityResumed(activity) }
      lifecycle.currentState = RESUMED
    }

    fun pause(beforeCallback: () -> Unit = {}) {
      lifecycle.currentState = STARTED
      beforeCallback()
      callbacks.forEach { it.onActivityPaused(activity) }
    }

    fun stop() {
      lifecycle.currentState = CREATED
    }

    fun destroy() {
      lifecycle.currentState = DESTROYED
      callbacks.forEach { it.onActivityDestroyed(activity) }
      if (apiLevel >= Build.VERSION_CODES.Q) {
        callbacks.forEach { it.onActivityPostDestroyed(activity) }
      }
    }
  }

  /**
   * A host app that takes a random step, chosen by [seed], each time [step] is called. A step moves
   * an Activity or a Fragment to an adjacent lifecycle state, registers a nav effect with
   * [fixture]'s pipeline, reports a back stack update of a nav effect, or disposes a nav effect's
   * registration.
   *
   * Activities move only as Android moves them, and a Fragment's lifecycle never goes past its
   * Activity's. Within those limits, the steps come in any order. They also cover nav effects in
   * unknown Activities and in Activities that aren't `LifecycleOwner`s, registering a destroyed nav
   * effect, steps taken while there's no scope, and nav states that throw while they're
   * unpublished.
   *
   * [toString] lists the steps taken so far, to reproduce a failure.
   */
  private class RandomHostApp(private val fixture: Fixture, private val seed: Int) {

    private val random = Random(seed)
    private val steps = mutableListOf<String>()

    private val activityTypes =
      listOf(
        HomeActivity::class,
        DetailActivity::class,
        SettingsActivity::class,
        PagerActivity::class,
      )
    private var activitiesLaunched = 0

    /** Activities that haven't been destroyed. */
    private val activities = mutableListOf<Labeled<TestActivity>>()

    /** Fragment lifecycle owners that haven't been destroyed, with their host Activity. */
    private val fragments = mutableListOf<Pair<Labeled<TestOwner>, TestActivity>>()

    /** Lifecycle owners of nav effects whose Activity is unknown, that haven't been destroyed. */
    private val unknownActivityOwners = mutableListOf<Labeled<TestOwner>>()

    private val effects = mutableListOf<Effect>()

    /** The nav states of every nav effect passed to `register()`, registered or not. */
    val navStates: List<Fixture.TestNavState>
      get() = effects.map { it.navState }

    /**
     * The nav states of the nav effects that are registered and whose lifecycle isn't destroyed.
     */
    val registeredNavStates: List<Fixture.TestNavState>
      get() = effects.filter { it.isRegistered }.map { it.navState }

    fun step() {
      val (description, action) = availableActionKinds().random(random).random(random)
      if (random.nextInt(10) == 0) {
        steps += "without a scope: $description"
        fixture.withoutScope(action)
      } else {
        steps += description
        action()
      }
    }

    /**
     * The actions available for the next step, grouped by kind, without empty groups. [step] picks
     * a kind first, so that kinds with many targets, e.g., back stack updates once many nav effects
     * have been registered, don't crowd out the others.
     */
    private fun availableActionKinds(): List<List<Pair<String, () -> Unit>>> {
      val (registered, unregistered) = effects.partition { it.isRegistered }
      return listOf(
          if (activitiesLaunched < MAX_ACTIVITIES) {
            listOf("launch Activity${activitiesLaunched + 1}" to ::launchActivity)
          } else {
            emptyList()
          },
          activities.flatMap { activityMoves(it) },
          fragments.flatMap { (fragment, host) ->
            ownerMoves(fragment, host.lifecycle.currentState)
          } + unknownActivityOwners.flatMap { ownerMoves(it, RESUMED) },
          registrations(),
          registered.map { effect ->
            "update the back stack of ${effect.name}" to { effect.onBackStackUpdate() }
          },
          registered.map { effect -> "dispose ${effect.name}" to { effect.dispose() } },
          // NavScopes can still call a registration that's no longer registered.
          unregistered.flatMap { effect ->
            listOf(
              "update the back stack of ${effect.name}, which isn't registered" to
                {
                  effect.onBackStackUpdate()
                },
              "dispose ${effect.name}, which isn't registered" to { effect.dispose() },
            )
          },
        )
        .filter { it.isNotEmpty() }
    }

    private fun launchActivity() {
      activitiesLaunched++
      val activity = fixture.activity(CREATED, type = activityTypes.random(random))
      activities += Labeled("Activity$activitiesLaunched", activity)
    }

    /** The moves Android can make from [activity]'s lifecycle state. */
    private fun activityMoves(activity: Labeled<TestActivity>): List<Pair<String, () -> Unit>> {
      val test = activity.value
      return when (test.lifecycle.currentState) {
        CREATED ->
          listOf(
            "start ${activity.label}" to { test.start() },
            "destroy ${activity.label}" to
              {
                test.destroy()
                activities -= activity
                limitFragmentsOf(test, DESTROYED)
              },
          )
        STARTED ->
          listOf(
            "resume ${activity.label}" to { test.resume() },
            "stop ${activity.label}" to
              {
                test.stop()
                limitFragmentsOf(test, CREATED)
              },
          )
        RESUMED ->
          listOf(
            "pause ${activity.label}" to
              {
                test.pause()
                limitFragmentsOf(test, STARTED)
              },
          )
        else -> emptyList()
      }
    }

    /** Moves the Fragments [host] hosts down to [state], if they're above it. */
    private fun limitFragmentsOf(host: TestActivity, state: Lifecycle.State) {
      fragments
        .filter { (_, fragmentHost) -> fragmentHost === host }
        .forEach { pair ->
          val lifecycle = pair.first.value.lifecycle
          if (lifecycle.currentState > state) {
            lifecycle.currentState = state
          }
          if (state == DESTROYED) {
            fragments -= pair
          }
        }
    }

    /**
     * The moves of [owner] to an adjacent lifecycle state no higher than [maxState], or to
     * `DESTROYED`.
     */
    private fun ownerMoves(
      owner: Labeled<TestOwner>,
      maxState: Lifecycle.State,
    ): List<Pair<String, () -> Unit>> {
      val lifecycle = owner.value.lifecycle
      val moves = mutableListOf<Pair<String, () -> Unit>>()
      val state = lifecycle.currentState
      val up = if (state == CREATED) STARTED else RESUMED
      if (state < RESUMED && up <= maxState) {
        moves += "move ${owner.label} to $up" to { lifecycle.currentState = up }
      }
      if (state > CREATED) {
        val down = if (state == RESUMED) STARTED else CREATED
        moves += "move ${owner.label} to $down" to { lifecycle.currentState = down }
      }
      moves +=
        "destroy ${owner.label}" to
          {
            lifecycle.currentState = DESTROYED
            fragments.removeAll { it.first === owner }
            unknownActivityOwners -= owner
          }
      return moves
    }

    private fun registrations(): List<Pair<String, () -> Unit>> {
      val registrations = mutableListOf<Pair<String, () -> Unit>>()
      activities.forEach { activity ->
        // This step may register a nav effect whose placement is already registered, which callers
        // of NavStatePipeline.register() must not do. The steps include it to check that at most
        // one nav state is published at a time even if a caller breaks that rule.
        registrations +=
          "register a nav effect owned by ${activity.label}" to
            {
              register(activity.label, activity.value.activity, activity.value)
            }
        registrations +=
          "register a Fragment in ${activity.label}" to
            {
              val state =
                listOf(CREATED, STARTED, RESUMED).filter {
                  it <= activity.value.lifecycle.currentState
                }
              val fragment =
                Labeled("Fragment${effects.size + 1}", fixture.owner(state.random(random)))
              fragments += fragment to activity.value
              register(fragment.label, activity.value.activity, fragment.value)
            }
      }
      registrations +=
        "register a nav effect in an unknown Activity" to
          {
            val owner = Labeled("Unknown${effects.size + 1}", fixture.owner(randomLiveState()))
            unknownActivityOwners += owner
            register(owner.label, activity = null, owner.value)
          }
      registrations +=
        "register a nav effect in an Activity that isn't a LifecycleOwner" to
          {
            val owner = Labeled("NoLifecycle${effects.size + 1}", fixture.owner(randomLiveState()))
            unknownActivityOwners += owner
            register(owner.label, fixture.activityWithoutLifecycle(), owner.value)
          }
      registrations +=
        "register a destroyed nav effect" to
          {
            register("Destroyed${effects.size + 1}", activity = null, fixture.owner(DESTROYED))
          }
      return registrations
    }

    private fun randomLiveState(): Lifecycle.State =
      listOf(CREATED, STARTED, RESUMED).random(random)

    private fun register(label: String, activity: Activity?, owner: LifecycleOwner) {
      val name = "$label#${effects.size + 1}"
      val unpublishThrows = random.nextInt(5) == 0
      val navState =
        fixture.navState(name) {
          check(!unpublishThrows) { "A scope observer failed while $name was unpublished" }
        }
      val registration =
        fixture.pipeline.register(
          fixture.scopes,
          NavEffectOwner(owner, activity).toPlacement(isInOverlayWindow = random.nextInt(4) == 0),
          navState,
        )
      effects += Effect(name, registration, navState, owner.lifecycle)
    }

    /** A value with the [label] it has in the steps. */
    private class Labeled<T>(val label: String, val value: T)

    private class Effect(
      val name: String,
      val registration: NavEffectRegistration?,
      val navState: Fixture.TestNavState,
      private val lifecycle: Lifecycle,
    ) {

      private var isDisposed = false

      val isRegistered: Boolean
        get() = registration != null && !isDisposed && lifecycle.currentState != DESTROYED

      fun onBackStackUpdate() {
        registration?.onBackStackUpdate()
      }

      fun dispose() {
        isDisposed = true
        registration?.dispose()
      }
    }

    override fun toString(): String =
      "seed $seed, steps taken:\n" + steps.joinToString("\n") { "  $it" }
  }

  private class Fixture private constructor(private val apiLevel: Int) {

    /** Lines the selector and publisher logged in the decision log, in order. */
    val loggedLines = mutableListOf<String>()

    val pipeline =
      NavStatePipeline(
        decisionLog = { line -> loggedLines += line() },
        apiLevel = apiLevel,
      )

    val scope: IScope = Scope(SentryOptions())

    private var providesScope = true

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    val scopes =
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

    /** Calls to the nav effects' staged nav state, e.g., "publish home", in order. */
    val calls = mutableListOf<String>()

    /** Names of the nav effects reported as unregistered, with the scope passed along. */
    val unregistered = mutableListOf<Pair<String, IScope?>>()

    /** The Activity lifecycle callbacks that [pipeline] has registered with [application]. */
    val callbacks = mutableListOf<ActivityLifecycleCallbacks>()

    private val application =
      mock<Application>().also {
        doAnswer { call ->
            callbacks += call.arguments[0] as ActivityLifecycleCallbacks
            null
          }
          .whenever(it)
          .registerActivityLifecycleCallbacks(any())
      }

    /**
     * Keeps owners alive, as `LifecycleRegistry` holds them weakly and throws once they're gone.
     */
    private val owners = mutableListOf<LifecycleOwner>()

    /** The owner of a Fragment's lifecycle in [state]. */
    fun owner(state: Lifecycle.State): TestOwner = TestOwner(state).also { owners += it }

    /**
     * An Activity that has moved to [state]. Its moves up to then will have called [callbacks] if
     * [pipeline] is already watching Activities.
     */
    fun activity(
      state: Lifecycle.State,
      type: KClass<out ScenarioActivity> = HomeActivity::class,
    ): TestActivity {
      val activity = TestActivity(type, application, callbacks, apiLevel)
      owners += activity
      if (state.isAtLeast(CREATED)) {
        activity.create()
      }
      if (state.isAtLeast(STARTED)) {
        activity.start()
      }
      if (state.isAtLeast(RESUMED)) {
        activity.resume()
      }
      return activity
    }

    fun activityWithoutLifecycle(): Activity =
      mock<Activity>().also { whenever(it.application).thenReturn(application) }

    fun navState(
      name: String,
      onUnpublish: () -> Unit = { calls += "unpublish $name" },
    ): TestNavState = TestNavState(name, onUnpublish)

    /**
     * Records the calls made to it, and tracks whether it's published the same way [StagedNavState]
     * does.
     */
    inner class TestNavState(private val name: String, private val onUnpublish: () -> Unit) :
      IStagedNavState {

      var isPublished = false
        private set

      override fun publishTo(scope: IScope) {
        isPublished = true
        calls += "publish $name"
      }

      override fun retryTransactionPublication(scope: IScope) {
        calls += "retry $name"
      }

      override fun unpublishFrom(scope: IScope) {
        isPublished = false
        onUnpublish()
      }

      override fun onUnregistered(scope: IScope?) {
        isPublished = false
        calls += "unregister $name"
        unregistered += name to scope
      }
    }

    /** A nav effect's registration, with whether its nav state is published. */
    class TestRegistration(
      private val registration: NavEffectRegistration,
      private val navState: TestNavState,
    ) : NavEffectRegistration by registration {

      val isPublished: Boolean
        get() = navState.isPublished
    }

    /**
     * Registers a nav effect of [owner], i.e., [activity] itself or a Fragment in it, without a
     * back stack update. [calls] and [unregistered] name the nav effect [name].
     */
    fun register(
      name: String,
      activity: TestActivity,
      owner: LifecycleOwner = activity,
    ): TestRegistration = register(activity.activity, owner, navState(name))

    /**
     * Registers a nav effect of [owner], a Fragment in [activity], without a back stack update.
     * [calls] and [unregistered] name the nav effect [name].
     */
    fun register(name: String, activity: Activity, owner: LifecycleOwner): TestRegistration =
      register(activity, owner, navState(name))

    /** Like [register], followed by the nav effect's first back stack update. */
    fun registerReady(
      name: String,
      activity: TestActivity,
      owner: LifecycleOwner = activity,
      onUnpublish: () -> Unit = { calls += "unpublish $name" },
    ): TestRegistration =
      register(activity.activity, owner, navState(name, onUnpublish)).also {
        it.onBackStackUpdate()
      }

    /**
     * Registers a nav effect of [owner], whose Activity is unknown, without a back stack update.
     * [calls] and [unregistered] name the nav effect [name].
     */
    fun registerInUnknownActivity(name: String, owner: LifecycleOwner): TestRegistration =
      register(activity = null, owner, navState(name))

    private fun register(
      activity: Activity?,
      owner: LifecycleOwner,
      navState: TestNavState,
    ): TestRegistration =
      TestRegistration(
        checkNotNull(
          pipeline.register(scopes, NavEffectOwner(owner, activity).toPlacement(), navState),
        ),
        navState,
      )

    /** Runs [block] while `configureScope` skips its callbacks, e.g., as if the SDK is closed. */
    fun withoutScope(block: () -> Unit) {
      providesScope = false
      try {
        block()
      } finally {
        providesScope = true
      }
    }

    companion object {
      fun create(apiLevel: Int = Build.VERSION_CODES.Q): Fixture = Fixture(apiLevel)
    }
  }

  private companion object {
    /** API levels on both sides of the change to the Activity callbacks in API 29. */
    val RANDOM_API_LEVELS = listOf(Build.VERSION_CODES.P, Build.VERSION_CODES.Q)
    const val RANDOM_RUNS = 200
    const val RANDOM_STEPS = 80

    /**
     * The most Activities a [RandomHostApp] launches, to keep each run's Activities interacting.
     */
    const val MAX_ACTIVITIES = 6
  }
}
