package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.Event.ON_CREATE
import androidx.lifecycle.Lifecycle.Event.ON_START
import androidx.lifecycle.Lifecycle.Event.ON_STOP
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.INITIALIZED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.IScopes
import kotlin.reflect.KClass
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers the [NavEvent]s that [NavEventSource] sends for each signal: the registration of a nav
 * effect, a lifecycle event of a nav effect, a back stack update, the disposal of a registration,
 * and an Activity lifecycle callback.
 *
 * [NavActivityWatcherTest] covers the Activity lifecycle callback that each Activity event comes
 * from at each API level, and [NavStatePipelineTest] covers [NavEventSource] connected to the other
 * stages of the nav state pipeline.
 */
@Suppress("LargeClass")
class NavEventSourceTest {

  // region registering a nav effect

  @Test
  fun `register() - sends EffectRegistered with the nav effect's lifecycle state, nav state, and scopes`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(STARTED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(owner, hostActivity = null).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.lifecycleState).isEqualTo(STARTED)
    assertThat(event.navState).isSameInstanceAs(fixture.navState)
    assertThat(event.scopes).isSameInstanceAs(fixture.scopes)
  }

  @Test
  fun `register() - sends no event for the lifecycle events that addObserver() replays`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(owner, hostActivity = null).toPlacement(),
      fixture.navState,
    )

    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.EffectRegistered::class)
  }

  @Test
  fun `register() - reports a nav effect in an overlay window as in an overlay window`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), home.activity).toPlacement(isInOverlayWindow = true),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.isInOverlayWindow).isTrue()
  }

  @Test
  fun `register() - reports a nav effect that isn't in an overlay window as not in an overlay window`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), home.activity).toPlacement(isInOverlayWindow = false),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.isInOverlayWindow).isFalse()
  }

  // endregion

  // region registering a nav effect: the nav effect's activity

  @Test
  fun `register() - reports the state of an activity that no earlier event has reported`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(STARTED), home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isEqualTo(RESUMED)
  }

  @Test
  fun `register() - reports no state for an activity that an activity event has reported`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(RESUMED, DetailActivity::class)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(detail, detail.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isNull()
  }

  @Test
  fun `register() - reports no state for an activity that an earlier nav effect's registration has reported`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.register(fixture.owner(RESUMED), home.activity)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isNull()
  }

  @Test
  fun `register() - reports CREATED as the state of an activity that isn't a LifecycleOwner`() {
    val fixture = Fixture.create()

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), fixture.activityWithoutLifecycle()).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isEqualTo(CREATED)
  }

  @Test
  fun `register() - reports CREATED as the state of an unknown activity`() {
    val fixture = Fixture.create()

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), hostActivity = null).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isEqualTo(CREATED)
  }

  @Test
  fun `register() - names the TrackedActivity of a nav effect after the class of its activity, with a number`() {
    val fixture = Fixture.create()
    val detail = fixture.activity(RESUMED, DetailActivity::class)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(RESUMED), detail.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.activity.name).isEqualTo("DetailActivity#1")
  }

  @Test
  fun `register() - gives nav effects in the same activity the same TrackedActivity`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    repeat(2) {
      fixture.eventSource.register(
        fixture.scopes,
        NavEffectOwner(fixture.owner(RESUMED), home.activity).toPlacement(),
        fixture.navState,
      )
    }

    val (first, second) = fixture.events.map { (it as NavEvent.EffectRegistered).effect }
    assertThat(second.activity).isSameInstanceAs(first.activity)
  }

  @Test
  fun `register() - gives a nav effect the TrackedActivity that its activity's events report`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(CREATED, DetailActivity::class)
    val created = fixture.events.single() as NavEvent.ActivityCreated

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(detail, detail.activity).toPlacement(),
      fixture.navState,
    )

    val registered = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(registered.effect.activity).isSameInstanceAs(created.activity)
  }

  @Test
  fun `register() - gives each nav effect in an unknown activity its own stand-in activity, named after the owner`() {
    val fixture = Fixture.create()
    val owner =
      NavEffectOwner("ListFragment", fixture.owner(RESUMED).lifecycle, hostActivity = null)

    repeat(2) {
      fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    }

    val (first, second) = fixture.events.map { (it as NavEvent.EffectRegistered).effect }
    assertThat(first.activity.name).isEqualTo("the unknown Activity of ListFragment#1")
    assertThat(second.activity.name).isEqualTo("the unknown Activity of ListFragment#1")
    assertThat(second.activity).isNotSameInstanceAs(first.activity)
  }

  // endregion

  // region registering a nav effect: the names of the nav effect and its owner

  @Test
  fun `register() - numbers the owners that have the same name, starting from 1`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    for (name in listOf("ListFragment", "ListFragment", "PickerDialog")) {
      fixture.eventSource.register(
        fixture.scopes,
        NavEffectOwner(name, fixture.owner(CREATED).lifecycle, home.activity).toPlacement(),
        fixture.navState,
      )
    }

    val effects = fixture.events.map { (it as NavEvent.EffectRegistered).effect }
    assertThat(effects.map { it.ownerName })
      .containsExactly("ListFragment#1", "ListFragment#2", "PickerDialog#1")
      .inOrder()
  }

  @Test
  fun `register() - names an owner's first nav effect after the owner, without a number of its own`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("PickerDialog", fixture.owner(RESUMED).lifecycle, home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.toString()).isEqualTo("PickerDialog#1 effect")
  }

  @Test
  fun `register() - numbers an owner's later nav effects from 2, and keeps the owner's number`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val owner = NavEffectOwner("ListFragment", fixture.owner(RESUMED).lifecycle, home.activity)

    repeat(3) {
      fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    }

    val effects = fixture.events.map { (it as NavEvent.EffectRegistered).effect }
    assertThat(effects.map { it.toString() })
      .containsExactly(
        "ListFragment#1 effect",
        "ListFragment#1 effect 2",
        "ListFragment#1 effect 3",
      )
      .inOrder()
    assertThat(effects.map { it.ownerName }.distinct()).containsExactly("ListFragment#1")
  }

  @Test
  fun `register() - keeps an owner's first name if a later nav effect gives the owner another name`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val lifecycle = fixture.owner(RESUMED).lifecycle

    for (name in listOf("Fragment", "Dialog")) {
      fixture.eventSource.register(
        fixture.scopes,
        NavEffectOwner(name, lifecycle, home.activity).toPlacement(),
        fixture.navState,
      )
    }

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.toString()).isEqualTo("Fragment#1 effect 2")
  }

  @Test
  fun `register() - names an owner that is its activity as the activity's earlier events did`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    fixture.activity(CREATED, DetailActivity::class)
    val secondDetail = fixture.activity(CREATED, DetailActivity::class)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(secondDetail, secondDetail.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.ownerName).isEqualTo("DetailActivity#2")
    assertThat(event.effect.activity.name).isEqualTo("DetailActivity#2")
  }

  @Test
  fun `register() - gives an owner that is its activity and the activity one number if no earlier event reported it`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(home, home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.ownerName).isEqualTo("HomeActivity#1")
    assertThat(event.effect.activity.name).isEqualTo("HomeActivity#1")
  }

  @Test
  fun `register() - gives an owner with the same name as an activity seen earlier a different number`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(RESUMED, DetailActivity::class)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("DetailActivity", fixture.owner(RESUMED).lifecycle, detail.activity)
        .toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.activity.name).isEqualTo("DetailActivity#1")
    assertThat(event.effect.ownerName).isEqualTo("DetailActivity#2")
  }

  @Test
  fun `register() - gives an activity with the same name as an owner seen earlier a different number`() {
    val fixture = Fixture.create()
    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("HomeActivity", fixture.owner(RESUMED).lifecycle, hostActivity = null)
        .toPlacement(),
      fixture.navState,
    )
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(home, home.activity).toPlacement(),
      fixture.navState,
    )

    val (first, second) = fixture.events.map { (it as NavEvent.EffectRegistered).effect }
    assertThat(first.ownerName).isEqualTo("HomeActivity#1")
    assertThat(second.ownerName).isEqualTo("HomeActivity#2")
    assertThat(second.activity.name).isEqualTo("HomeActivity#2")
  }

  @Test
  fun `register() - counts an owner's disposed nav effects when it numbers the owner's next one`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val owner = NavEffectOwner("ListFragment", fixture.owner(RESUMED).lifecycle, home.activity)
    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)!!.dispose()

    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.toString()).isEqualTo("ListFragment#1 effect 2")
  }

  @Test
  fun `register() - doesn't count an owner's later nav effects when it numbers the next owner and its nav effects`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val firstOwner = NavEffectOwner("ListFragment", fixture.owner(CREATED).lifecycle, home.activity)
    repeat(2) {
      fixture.eventSource.register(fixture.scopes, firstOwner.toPlacement(), fixture.navState)
    }

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("ListFragment", fixture.owner(CREATED).lifecycle, home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.toString()).isEqualTo("ListFragment#2 effect")
  }

  // endregion

  // region registering a nav effect: watching activities

  @Test
  fun `register() - starts watching the activities of the application of the nav effect's activity`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(home, home.activity).toPlacement(),
      fixture.navState,
    )

    fixture.events.clear()
    fixture.activity(INITIALIZED, DetailActivity::class).create()
    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.ActivityCreated::class)
  }

  @Test
  fun `register() - starts watching activities with the first nav effect whose activity has an application`() {
    val fixture = Fixture.create()
    fixture.register(fixture.activity(RESUMED, isAttached = false))
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(home, home.activity).toPlacement(),
      fixture.navState,
    )

    fixture.events.clear()
    fixture.activity(INITIALIZED, DetailActivity::class).create()
    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.ActivityCreated::class)
  }

  // endregion

  // region registering a nav effect: a destroyed lifecycle

  @Test
  fun `register() - sends EffectRefused with the owner's numbered name and returns null for a destroyed lifecycle`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(DESTROYED)

    val registration =
      fixture.eventSource.register(
        fixture.scopes,
        NavEffectOwner("ListFragment", owner.lifecycle, hostActivity = null).toPlacement(),
        fixture.navState,
      )

    assertThat(registration).isNull()
    val event = fixture.events.single() as NavEvent.EffectRefused
    assertThat(event.ownerName).isEqualTo("ListFragment#1")
  }

  @Test
  fun `register() - doesn't observe a destroyed lifecycle`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(DESTROYED)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(owner, hostActivity = null).toPlacement(),
      fixture.navState,
    )

    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `register() - counts the owner of a refused nav effect when it numbers later owners`() {
    val fixture = Fixture.create()
    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("ListFragment", fixture.owner(DESTROYED).lifecycle, hostActivity = null)
        .toPlacement(),
      fixture.navState,
    )

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("ListFragment", fixture.owner(CREATED).lifecycle, hostActivity = null)
        .toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.ownerName).isEqualTo("ListFragment#2")
  }

  @Test
  fun `register() - keeps an owner's number when it refuses a nav effect after the owner is destroyed`() {
    val fixture = Fixture.create()
    val lifecycleOwner = fixture.owner(CREATED)
    val owner = NavEffectOwner("ListFragment", lifecycleOwner.lifecycle, hostActivity = null)
    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    lifecycleOwner.lifecycle.currentState = DESTROYED

    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)

    val event = fixture.events.last() as NavEvent.EffectRefused
    assertThat(event.ownerName).isEqualTo("ListFragment#1")
  }

  @Test
  fun `register() - still reports the state of an activity after refusing a nav effect in it`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(DESTROYED), home.activity).toPlacement(),
      fixture.navState,
    )

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(STARTED), home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isEqualTo(RESUMED)
  }

  // endregion

  // region registering a nav effect: a lifecycle that can't be observed

  @Test
  fun `register() - throws what addObserver() throws without sending an event`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("addObserver failed")
    val owner = fixture.ownerThatCantBeObserved(failure)

    val thrown =
      assertFailsWith<IllegalStateException> {
        fixture.eventSource.register(
          fixture.scopes,
          NavEffectOwner(owner, hostActivity = null).toPlacement(),
          fixture.navState,
        )
      }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `register() - counts an owner whose addObserver() threw when it numbers later owners`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.failToRegister(home.activity, name = "ListFragment")

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner("ListFragment", fixture.owner(CREATED).lifecycle, home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.ownerName).isEqualTo("ListFragment#2")
  }

  @Test
  fun `register() - keeps the numbers of an owner and its activity when retried after addObserver() threw`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val lifecycle = mock<Lifecycle>()
    whenever(lifecycle.currentState).thenReturn(RESUMED)
    doThrow(IllegalStateException("addObserver failed"))
      .doNothing()
      .whenever(lifecycle)
      .addObserver(any())
    val owner = NavEffectOwner("ListFragment", lifecycle, home.activity)
    assertFailsWith<IllegalStateException> {
      fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    }

    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.effect.ownerName).isEqualTo("ListFragment#1")
    assertThat(event.effect.activity.name).isEqualTo("HomeActivity#1")
  }

  @Test
  fun `register() - doesn't count a nav effect for which addObserver() threw when it numbers the owner's next one`() {
    val fixture = Fixture.create()
    val lifecycle = mock<Lifecycle>()
    whenever(lifecycle.currentState).thenReturn(RESUMED)
    doNothing()
      .doThrow(IllegalStateException("addObserver failed"))
      .doNothing()
      .whenever(lifecycle)
      .addObserver(any())
    val owner = NavEffectOwner("ListFragment", lifecycle, hostActivity = null)
    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    assertFailsWith<IllegalStateException> {
      fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)
    }

    fixture.eventSource.register(fixture.scopes, owner.toPlacement(), fixture.navState)

    val event = fixture.events.last() as NavEvent.EffectRegistered
    assertThat(event.effect.toString()).isEqualTo("ListFragment#1 effect 2")
  }

  @Test
  fun `register() - still reports the state of an activity after addObserver() threw for a nav effect in it`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.failToRegister(home.activity)

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(fixture.owner(STARTED), home.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.single() as NavEvent.EffectRegistered
    assertThat(event.newActivityState).isEqualTo(RESUMED)
  }

  @Test
  fun `register() - doesn't start watching activities if addObserver() throws`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val owner = fixture.ownerThatCantBeObserved()

    assertFailsWith<IllegalStateException> {
      fixture.eventSource.register(
        fixture.scopes,
        NavEffectOwner(owner, home.activity).toPlacement(),
        fixture.navState,
      )
    }

    fixture.activity(INITIALIZED, DetailActivity::class).create()
    assertThat(fixture.events).isEmpty()
  }

  // endregion

  // region the lifecycle events of a registered nav effect

  @Test
  fun `a nav effect that resumes sends EffectLifecycleResumed`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(STARTED)
    val registration = fixture.register(owner, activity = null)
    fixture.events.clear()

    owner.lifecycle.currentState = RESUMED

    val event = fixture.events.single() as NavEvent.EffectLifecycleResumed
    assertThat(event.effect).isSameInstanceAs(registration.effect)
  }

  @Test
  fun `a nav effect that pauses sends EffectLifecyclePaused`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(RESUMED)
    val registration = fixture.register(owner, activity = null)
    fixture.events.clear()

    owner.lifecycle.currentState = STARTED

    val event = fixture.events.single() as NavEvent.EffectLifecyclePaused
    assertThat(event.effect).isSameInstanceAs(registration.effect)
  }

  @Test
  fun `a nav effect that is created, started, or stopped sends EffectLifecycleChanged with the lifecycle event`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(INITIALIZED)
    val registration = fixture.register(owner, activity = null)
    fixture.events.clear()

    owner.lifecycle.currentState = STARTED
    owner.lifecycle.currentState = CREATED

    val events = fixture.events.map { it as NavEvent.EffectLifecycleChanged }
    assertThat(events.map { it.lifecycleEvent })
      .containsExactly(ON_CREATE, ON_START, ON_STOP)
      .inOrder()
    assertThat(events.map { it.effect }.distinct()).containsExactly(registration.effect)
  }

  @Test
  fun `a nav effect registered during a lifecycle dispatch sends the lifecycle events dispatched to it afterwards`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(INITIALIZED)
    // While a LifecycleRegistry is dispatching ON_CREATE to an earlier observer, addObserver()
    // dispatches no event to a new observer. The new observer receives its events once that
    // dispatch is over, by which time register() will have returned.
    owner.lifecycle.addObserver(
      LifecycleEventObserver { _, event ->
        if (event == ON_CREATE) {
          fixture.eventSource.register(
            fixture.scopes,
            NavEffectOwner(owner, hostActivity = null).toPlacement(),
            fixture.navState,
          )
        }
      },
    )

    owner.lifecycle.currentState = STARTED

    assertThat(fixture.events.first()).isInstanceOf(NavEvent.EffectRegistered::class.java)
    val laterEvents = fixture.events.drop(1).map { it as NavEvent.EffectLifecycleChanged }
    assertThat(laterEvents.map { it.lifecycleEvent }).containsExactly(ON_CREATE, ON_START).inOrder()
  }

  @Test
  fun `a nav effect that pauses along with its activity reports that the activity has paused`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.register(home)
    fixture.events.clear()

    home.pause()

    val event = fixture.events.first() as NavEvent.EffectLifecyclePaused
    assertThat(event.hasActivityPaused).isTrue()
  }

  @Test
  fun `a nav effect that pauses in its resumed activity reports that the activity hasn't paused`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val page = fixture.owner(RESUMED)
    fixture.register(page, home.activity)
    fixture.events.clear()

    page.lifecycle.currentState = STARTED

    val event = fixture.events.single() as NavEvent.EffectLifecyclePaused
    assertThat(event.hasActivityPaused).isFalse()
  }

  @Test
  fun `a nav effect that pauses before its paused activity's pause callback reports that the activity has paused`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val destination = fixture.owner(RESUMED)
    fixture.register(destination, home.activity)
    fixture.events.clear()

    // The lifecycle of the Activity pauses here, but the Activity's pause callback isn't called.
    home.lifecycle.currentState = STARTED
    destination.lifecycle.currentState = STARTED

    val event = fixture.events.single() as NavEvent.EffectLifecyclePaused
    assertThat(event.hasActivityPaused).isTrue()
  }

  @Test
  fun `a nav effect that pauses in an unknown activity reports that the activity has paused`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(RESUMED)
    fixture.register(owner, activity = null)
    fixture.events.clear()

    owner.lifecycle.currentState = STARTED

    val event = fixture.events.single() as NavEvent.EffectLifecyclePaused
    assertThat(event.hasActivityPaused).isTrue()
  }

  @Test
  fun `a nav effect that pauses in an activity that isn't a LifecycleOwner reports that the activity hasn't paused`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(RESUMED)
    fixture.register(owner, fixture.activityWithoutLifecycle())
    fixture.events.clear()

    owner.lifecycle.currentState = STARTED

    val event = fixture.events.single() as NavEvent.EffectLifecyclePaused
    assertThat(event.hasActivityPaused).isFalse()
  }

  @Test
  fun `a nav effect that is destroyed sends EffectUnregistered`() {
    val fixture = Fixture.create()
    val page = fixture.owner(CREATED)
    val registration = fixture.register(page, fixture.activity(RESUMED).activity)
    fixture.events.clear()

    page.lifecycle.currentState = DESTROYED

    val event = fixture.events.single() as NavEvent.EffectUnregistered
    assertThat(event.effect).isSameInstanceAs(registration.effect)
  }

  @Test
  fun `a nav effect that is destroyed in an unknown activity sends ActivityDestroying, then EffectUnregistered`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(CREATED)
    val registration = fixture.register(owner, activity = null)
    fixture.events.clear()

    owner.lifecycle.currentState = DESTROYED

    assertThat(fixture.events.map { it::class })
      .containsExactly(NavEvent.ActivityDestroying::class, NavEvent.EffectUnregistered::class)
      .inOrder()
    val destroying = fixture.events.first() as NavEvent.ActivityDestroying
    assertThat(destroying.activity).isSameInstanceAs(registration.effect.activity)
  }

  // endregion

  // region the back stack updates of a registered nav effect

  @Test
  fun `onBackStackUpdate() - sends BackStackUpdated for the nav effect on each call`() {
    val fixture = Fixture.create()
    val registration = fixture.register(fixture.activity(RESUMED))
    fixture.events.clear()

    registration.onBackStackUpdate()
    registration.onBackStackUpdate()

    val events = fixture.events.map { it as NavEvent.BackStackUpdated }
    assertThat(events.map { it.effect }).containsExactly(registration.effect, registration.effect)
  }

  @Test
  fun `onBackStackUpdate() - sends nothing after the registration is disposed`() {
    val fixture = Fixture.create()
    val registration = fixture.register(fixture.activity(RESUMED))
    registration.dispose()
    fixture.events.clear()

    registration.onBackStackUpdate()

    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `onBackStackUpdate() - sends nothing after the nav effect is destroyed`() {
    val fixture = Fixture.create()
    val page = fixture.owner(CREATED)
    val registration = fixture.register(page, fixture.activity(RESUMED).activity)
    page.lifecycle.currentState = DESTROYED
    fixture.events.clear()

    registration.onBackStackUpdate()

    assertThat(fixture.events).isEmpty()
  }

  // endregion

  // region disposing a registration

  @Test
  fun `dispose() - sends EffectUnregistered for the nav effect`() {
    val fixture = Fixture.create()
    val registration = fixture.register(fixture.activity(RESUMED))
    fixture.events.clear()

    registration.dispose()

    val event = fixture.events.single() as NavEvent.EffectUnregistered
    assertThat(event.effect).isSameInstanceAs(registration.effect)
  }

  @Test
  fun `dispose() - sends ActivityDestroying for the stand-in of an unknown activity, then EffectUnregistered`() {
    val fixture = Fixture.create()
    val registration = fixture.register(fixture.owner(RESUMED), activity = null)
    fixture.events.clear()

    registration.dispose()

    assertThat(fixture.events.map { it::class })
      .containsExactly(NavEvent.ActivityDestroying::class, NavEvent.EffectUnregistered::class)
      .inOrder()
    val destroying = fixture.events.first() as NavEvent.ActivityDestroying
    assertThat(destroying.activity).isSameInstanceAs(registration.effect.activity)
  }

  @Test
  fun `dispose() - sends EffectUnregistered even if onEvent() throws for an unknown activity's ActivityDestroying`() {
    val failure = IllegalStateException("onEvent failed")
    val fixture = Fixture.create(onEvent = { if (it is NavEvent.ActivityDestroying) throw failure })
    val registration = fixture.register(fixture.owner(RESUMED), activity = null)
    fixture.events.clear()

    val thrown = assertFailsWith<IllegalStateException> { registration.dispose() }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(fixture.events.map { it::class })
      .containsExactly(NavEvent.ActivityDestroying::class, NavEvent.EffectUnregistered::class)
      .inOrder()
    val unregistered = fixture.events.last() as NavEvent.EffectUnregistered
    assertThat(unregistered.effect).isSameInstanceAs(registration.effect)
  }

  @Test
  fun `dispose() - stops observing the nav effect's lifecycle`() {
    val fixture = Fixture.create()
    val page = fixture.owner(RESUMED)
    val registration = fixture.register(page, fixture.activity(RESUMED).activity)

    registration.dispose()

    assertThat(page.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `dispose() - stops the nav effect's later lifecycle events from being sent`() {
    val fixture = Fixture.create()
    val page = fixture.owner(RESUMED)
    val registration = fixture.register(page, fixture.activity(RESUMED).activity)
    registration.dispose()
    fixture.events.clear()

    page.lifecycle.currentState = CREATED
    page.lifecycle.currentState = DESTROYED

    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `dispose() - sends nothing on a repeated call`() {
    val fixture = Fixture.create()
    val registration = fixture.register(fixture.owner(RESUMED), activity = null)
    registration.dispose()
    fixture.events.clear()

    registration.dispose()

    assertThat(fixture.events).isEmpty()
  }

  @Test
  fun `dispose() - sends nothing for a nav effect that has been destroyed`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(CREATED)
    val registration = fixture.register(owner, activity = null)
    owner.lifecycle.currentState = DESTROYED
    fixture.events.clear()

    registration.dispose()

    assertThat(fixture.events).isEmpty()
  }

  // endregion

  // region activity lifecycle callbacks

  @Test
  fun `an activity that is created sends ActivityCreated`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(INITIALIZED, DetailActivity::class)

    detail.create()

    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.ActivityCreated::class)
  }

  @Test
  fun `an activity that resumes sends ActivityResumed`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(STARTED, DetailActivity::class)
    fixture.events.clear()

    detail.resume()

    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.ActivityResumed::class)
  }

  @Test
  fun `an activity that pauses sends ActivityPaused`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(RESUMED, DetailActivity::class)
    fixture.events.clear()

    detail.pause()

    assertThat(fixture.events.map { it::class }).containsExactly(NavEvent.ActivityPaused::class)
  }

  @Test
  fun `an activity that is destroyed sends ActivityDestroying, then ActivityDestroyed`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(CREATED, DetailActivity::class)
    fixture.events.clear()

    detail.destroy()

    assertThat(fixture.events.map { it::class })
      .containsExactly(NavEvent.ActivityDestroying::class, NavEvent.ActivityDestroyed::class)
      .inOrder()
  }

  @Test
  fun `every event of an activity reports the same TrackedActivity, named after the activity's class with a number`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(INITIALIZED, DetailActivity::class)

    detail.create()
    detail.start()
    detail.resume()
    detail.pause()
    detail.stop()
    detail.destroy()

    val events = fixture.events
    val trackedActivities =
      listOf(
        (events[0] as NavEvent.ActivityCreated).activity,
        (events[1] as NavEvent.ActivityResumed).activity,
        (events[2] as NavEvent.ActivityPaused).activity,
        (events[3] as NavEvent.ActivityDestroying).activity,
        (events[4] as NavEvent.ActivityDestroyed).activity,
      )
    assertThat(trackedActivities.distinct()).hasSize(1)
    assertThat(trackedActivities.first().name).isEqualTo("DetailActivity#1")
  }

  @Test
  fun `two activities of the same class are reported as different TrackedActivities with different numbers`() {
    val fixture = Fixture.create()
    fixture.watchActivities()

    fixture.activity(INITIALIZED, DetailActivity::class).create()
    fixture.activity(INITIALIZED, DetailActivity::class).create()

    val (first, second) = fixture.events.map { (it as NavEvent.ActivityCreated).activity }
    assertThat(second).isNotSameInstanceAs(first)
    assertThat(first.name).isEqualTo("DetailActivity#1")
    assertThat(second.name).isEqualTo("DetailActivity#2")
  }

  @Test
  fun `activities of different classes are numbered separately`() {
    val fixture = Fixture.create()
    fixture.watchActivities()

    fixture.activity(INITIALIZED, HomeActivity::class).create()
    fixture.activity(INITIALIZED, DetailActivity::class).create()

    val names = fixture.events.map { (it as NavEvent.ActivityCreated).activity.name }
    assertThat(names).containsExactly("HomeActivity#1", "DetailActivity#1").inOrder()
  }

  @Test
  fun `an activity recreated after its destruction gets the next number`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    fixture.activity(CREATED, DetailActivity::class).destroy()
    fixture.events.clear()

    fixture.activity(INITIALIZED, DetailActivity::class).create()

    val event = fixture.events.single() as NavEvent.ActivityCreated
    assertThat(event.activity.name).isEqualTo("DetailActivity#2")
  }

  @Test
  fun `an activity first reported by a nav effect's registration sends its later pause and destruction events`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val registration = fixture.register(fixture.owner(RESUMED), home.activity)
    fixture.events.clear()

    home.pause()
    home.stop()
    home.destroy()

    assertThat(fixture.events.map { it::class })
      .containsExactly(
        NavEvent.ActivityPaused::class,
        NavEvent.ActivityDestroying::class,
        NavEvent.ActivityDestroyed::class,
      )
      .inOrder()
    val paused = fixture.events.first() as NavEvent.ActivityPaused
    assertThat(paused.activity).isSameInstanceAs(registration.effect.activity)
  }

  @Test
  fun `an activity first reported by ActivityResumed sends its later pause and destruction events`() {
    val fixture = Fixture.create()
    val home = fixture.activity(STARTED)
    fixture.watchActivities()

    home.resume()
    home.pause()
    home.stop()
    home.destroy()

    assertThat(fixture.events.map { it::class })
      .containsExactly(
        NavEvent.ActivityResumed::class,
        NavEvent.ActivityPaused::class,
        NavEvent.ActivityDestroying::class,
        NavEvent.ActivityDestroyed::class,
      )
      .inOrder()
  }

  @Test
  fun `an activity that no event has reported sends only ActivityDestroyed when it pauses and is destroyed`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.watchActivities()

    home.pause()
    home.stop()
    home.destroy()

    val event = fixture.events.single() as NavEvent.ActivityDestroyed
    assertThat(event.activity.name).isEqualTo("HomeActivity#1")
  }

  @Test
  fun `an activity whose own nav effect was refused keeps the refused owner's number in its later event`() {
    val fixture = Fixture.create()
    val home = fixture.activity(CREATED)
    fixture.watchActivities()
    // The nav effect is refused between the Activity's lifecycle being destroyed and the Activity's
    // destruction callbacks.
    home.lifecycle.currentState = DESTROYED
    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(home, home.activity).toPlacement(),
      fixture.navState,
    )

    home.destroy()

    val refused = fixture.events.first() as NavEvent.EffectRefused
    val destroyed = fixture.events.last() as NavEvent.ActivityDestroyed
    assertThat(refused.ownerName).isEqualTo("HomeActivity#1")
    assertThat(destroyed.activity.name).isEqualTo("HomeActivity#1")
  }

  @Test
  fun `an activity keeps its number after its destruction has been reported`() {
    val fixture = Fixture.create()
    fixture.watchActivities()
    val detail = fixture.activity(CREATED, DetailActivity::class)
    detail.destroy()

    fixture.eventSource.register(
      fixture.scopes,
      NavEffectOwner(detail, detail.activity).toPlacement(),
      fixture.navState,
    )

    val event = fixture.events.last() as NavEvent.EffectRefused
    assertThat(event.ownerName).isEqualTo("DetailActivity#1")
  }

  @Test
  fun `an activity's events are still sent after its nav effect is unregistered`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.register(home).dispose()
    fixture.events.clear()

    home.pause()
    home.stop()
    home.destroy()

    assertThat(fixture.events.map { it::class })
      .containsExactly(
        NavEvent.ActivityPaused::class,
        NavEvent.ActivityDestroying::class,
        NavEvent.ActivityDestroyed::class,
      )
      .inOrder()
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
   * An Activity whose moves call [callbacks] as Android does on API 29+: see "Android ordering
   * assumptions" in the package README.
   */
  private class TestActivity(
    type: KClass<out ScenarioActivity>,
    application: Application?,
    private val callbacks: List<ActivityLifecycleCallbacks>,
  ) : LifecycleOwner {

    val activity: ScenarioActivity = Mockito.mock(type.java)

    override val lifecycle: LifecycleRegistry = LifecycleRegistry.createUnsafe(this)

    init {
      whenever(activity.application).thenReturn(application)
      whenever(activity.lifecycle).thenReturn(lifecycle)
    }

    fun create() {
      callbacks.forEach { it.onActivityPreCreated(activity, null) }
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

    fun pause() {
      lifecycle.currentState = STARTED
      callbacks.forEach { it.onActivityPaused(activity) }
    }

    fun stop() {
      lifecycle.currentState = CREATED
    }

    fun destroy() {
      lifecycle.currentState = DESTROYED
      callbacks.forEach { it.onActivityDestroyed(activity) }
      callbacks.forEach { it.onActivityPostDestroyed(activity) }
    }
  }

  private class Fixture private constructor(onEvent: (NavEvent) -> Unit) {

    /** The events that [eventSource] has sent, in order. */
    val events = mutableListOf<NavEvent>()

    /** Expects the Activity lifecycle callbacks of API 29+, which [TestActivity] calls. */
    val eventSource =
      NavEventSource(
        onEvent = {
          events += it
          onEvent(it)
        },
        apiLevel = Build.VERSION_CODES.Q,
      )

    val navState = mock<IStagedNavState>()

    val scopes = mock<IScopes>()

    /** The callbacks that [eventSource] has registered with [application]. */
    private val callbacks = mutableListOf<ActivityLifecycleCallbacks>()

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

    /**
     * A lifecycle owner in [state] that isn't an Activity, e.g., the owner of a Fragment's view
     * lifecycle.
     */
    fun owner(state: Lifecycle.State): TestOwner = TestOwner(state).also { owners += it }

    /**
     * An Activity that has moved to [state]. Its moves up to then will have called the Activity
     * lifecycle callbacks of [eventSource] if [eventSource] is already watching Activities.
     */
    fun activity(
      state: Lifecycle.State,
      type: KClass<out ScenarioActivity> = HomeActivity::class,
      isAttached: Boolean = true,
    ): TestActivity {
      val application = if (isAttached) application else null
      val activity = TestActivity(type, application, callbacks)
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

    /**
     * A lifecycle owner that isn't an Activity, whose lifecycle is in the `RESUMED` state and
     * throws [failure] from `addObserver()`.
     */
    fun ownerThatCantBeObserved(
      failure: Throwable = IllegalStateException("addObserver failed"),
    ): LifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle: Lifecycle =
          mock<Lifecycle>().also {
            whenever(it.currentState).thenReturn(RESUMED)
            doThrow(failure).whenever(it).addObserver(any())
          }
      }

    /**
     * Calls `register()` for a nav effect whose owner is a Fragment in [activity], is named [name],
     * and has a lifecycle that can't be observed. Checks that the call throws.
     */
    fun failToRegister(activity: Activity, name: String = "ListFragment") {
      assertFailsWith<IllegalStateException> {
        eventSource.register(
          scopes,
          NavEffectOwner(name, ownerThatCantBeObserved().lifecycle, activity).toPlacement(),
          navState,
        )
      }
    }

    /**
     * Makes [eventSource] start watching Activities, by registering a nav effect of a new
     * `SettingsActivity`, and then clears [events].
     */
    fun watchActivities() {
      register(activity(CREATED, SettingsActivity::class))
      events.clear()
    }

    /** Registers a nav effect of [activity]. */
    fun register(activity: TestActivity): TestRegistration =
      register(owner = activity, activity = activity.activity)

    /**
     * Registers a nav effect of [owner]. [activity] is the Activity that hosts [owner], or `null`
     * if the nav effect's Activity is unknown.
     */
    fun register(owner: LifecycleOwner, activity: Activity?): TestRegistration {
      val registration =
        checkNotNull(
          eventSource.register(scopes, NavEffectOwner(owner, activity).toPlacement(), navState),
        )
      return TestRegistration(registration, (events.last() as NavEvent.EffectRegistered).effect)
    }

    /**
     * A nav effect's registration, with the [effect] reported by its [NavEvent.EffectRegistered].
     */
    class TestRegistration(
      registration: NavEventSource.Registration,
      val effect: TrackedNavEffect,
    ) : NavEventSource.Registration by registration

    companion object {
      /** [onEvent] is called with each event after the event has been added to [events]. */
      fun create(onEvent: (NavEvent) -> Unit = {}): Fixture = Fixture(onEvent)
    }
  }
}
