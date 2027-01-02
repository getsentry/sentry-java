package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.sentry.IScope
import io.sentry.IScopes
import kotlin.random.Random
import org.junit.Test
import org.mockito.kotlin.mock

class NavEffectSelectorTest {

  private val loggedLines = mutableListOf<String>()
  private val selector = NavEffectSelector(decisionLog = { line -> loggedLines += line() })

  private val home = TrackedActivity("HomeActivity#1")
  private val detail = TrackedActivity("DetailActivity#1")

  @Test
  fun `no activity or nav effect is selected before the first event`() {
    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedEffect).isNull()
  }

  // region a nav effect becoming selected

  @Test
  fun `a resumed nav effect isn't selected until its first back stack update`() {
    selector.onActivityResumed(home)
    val effect = TrackedNavEffect("owner", home)
    selector.onEffectRegistered(effect)
    selector.onEffectLifecycleResumed(effect)
    assertThat(selector.selectedEffect).isNull()

    selector.onBackStackUpdated(effect)

    assertThat(selector.selectedEffect).isSameInstanceAs(effect)
  }

  @Test
  fun `a nav effect first updated before its created activity resumes is selected`() {
    selector.onActivityCreated(home)
    val homeEffect = TrackedNavEffect("owner", home)
    selector.onEffectRegistered(homeEffect)

    selector.onBackStackUpdated(homeEffect)

    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `a nav effect first updated in its resumed activity isn't selected until the nav effect resumes`() {
    selector.onActivityResumed(home)
    val preloaded = registerReadyNavEffect(home, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isNull()

    selector.onEffectLifecycleResumed(preloaded)

    assertThat(selector.selectedEffect).isSameInstanceAs(preloaded)
  }

  @Test
  fun `a nav effect in an activity that is neither resumed nor selected isn't selected until that activity resumes`() {
    selector.onActivityResumed(home)
    selector.onActivityPaused(home)
    selector.onActivityResumed(detail)
    selector.onActivityPaused(detail)
    val homeEffect = TrackedNavEffect("owner", home)
    selector.onEffectRegistered(homeEffect)

    selector.onBackStackUpdated(homeEffect)
    assertThat(selector.selectedEffect).isNull()

    selector.onActivityResumed(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `a nav effect registered while resumed is selected in its resumed activity`() {
    selector.onActivityResumed(home)
    val page = TrackedNavEffect("page", home)

    selector.onEffectRegistered(page, lifecycleState = RESUMED)
    selector.onBackStackUpdated(page)

    assertThat(selector.selectedEffect).isSameInstanceAs(page)
  }

  @Test
  fun `a nav effect that resumes in an activity whose resume wasn't reported selects that activity`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    val detailEffect = registerReadyNavEffect(detail, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)

    selector.onEffectLifecycleResumed(detailEffect)

    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)
  }

  @Test
  fun `of two nav effects in a resumed activity, the one that resumed last is selected`() {
    selector.onActivityResumed(home)
    val list = registerReadyNavEffect(home, isLifecycleResumed = false)
    val pane = registerReadyNavEffect(home, isLifecycleResumed = false)

    selector.onEffectLifecycleResumed(pane)
    selector.onEffectLifecycleResumed(list)

    assertThat(selector.selectedEffect).isSameInstanceAs(list)
  }

  // endregion

  // region nav effects that are ready before their activity resumes

  @Test
  fun `of two nav effects first updated before their activity resumes, the last one is selected before and after`() {
    selector.onActivityCreated(home)
    registerReadyNavEffect(home, isLifecycleResumed = false)
    val updatedLast = registerReadyNavEffect(home, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isSameInstanceAs(updatedLast)

    selector.onActivityResumed(home)

    assertThat(selector.selectedEffect).isSameInstanceAs(updatedLast)
  }

  @Test
  fun `a nav effect that resumes outranks one that was first updated later but hasn't resumed`() {
    selector.onActivityCreated(home)
    val visible = registerReadyNavEffect(home, isLifecycleResumed = false)
    registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)

    selector.onEffectLifecycleResumed(visible)

    assertThat(selector.selectedEffect).isSameInstanceAs(visible)
  }

  @Test
  fun `a nav effect that has resumed outranks one first updated while their activity is paused`() {
    selector.onActivityResumed(home)
    val visible = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onEffectLifecyclePaused(visible)

    registerReadyNavEffect(home, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isSameInstanceAs(visible)

    selector.onActivityResumed(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(visible)

    selector.onEffectLifecycleResumed(visible)
    assertThat(selector.selectedEffect).isSameInstanceAs(visible)
  }

  @Test
  fun `a nav effect that has resumed outranks one that never did while their activity is in the background`() {
    selector.onActivityCreated(home)
    val visible = registerReadyNavEffect(home, isLifecycleResumed = false)
    registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(visible)

    selector.onActivityPaused(home)
    selector.onEffectLifecyclePaused(visible)
    assertThat(selector.selectedEffect).isSameInstanceAs(visible)

    selector.onActivityResumed(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(visible)
  }

  @Test
  fun `a nav effect that never resumed isn't selected when a fragment's nav effect pauses in their resumed activity`() {
    selector.onActivityCreated(home)
    val visible = registerReadyNavEffect(home, isLifecycleResumed = false)
    registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(visible)

    selector.onEffectLifecyclePaused(visible)
    assertThat(selector.selectedEffect).isNull()

    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `a nav effect that never resumed isn't selected when a resumed one beside it is unregistered`() {
    selector.onActivityCreated(home)
    val visible = registerReadyNavEffect(home, isLifecycleResumed = false)
    registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(visible)

    selector.onEffectUnregistered(visible)

    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `a nav effect that never resumed stays selected when another one that never resumed is unregistered`() {
    selector.onActivityCreated(home)
    val first = registerReadyNavEffect(home, isLifecycleResumed = false)
    val second = registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(second)

    selector.onEffectUnregistered(first)

    assertThat(selector.selectedEffect).isSameInstanceAs(second)
  }

  @Test
  fun `a nav effect first updated in a paused activity is selected once the one that resumed there is unregistered`() {
    selector.onActivityResumed(home)
    val replaced = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onEffectLifecyclePaused(replaced)
    val replacement = registerReadyNavEffect(home, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isSameInstanceAs(replaced)

    selector.onEffectUnregistered(replaced)

    assertThat(selector.selectedEffect).isSameInstanceAs(replacement)
  }

  @Test
  fun `a nav effect that pauses doesn't keep one in another activity from being selected when that activity resumes`() {
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)
    val detailEffect = registerReadyNavEffect(detail, isLifecycleResumed = false)
    selector.onEffectLifecyclePaused(page)
    assertThat(selector.selectedEffect).isNull()

    selector.onActivityResumed(detail)

    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)
  }

  @Test
  fun `a nav effect first updated before its activity resumed is selected when it resumes after another one pauses`() {
    selector.onActivityCreated(home)
    val firstTab = registerReadyNavEffect(home, isLifecycleResumed = false)
    val secondTab = registerReadyNavEffect(home, isLifecycleResumed = false)
    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(firstTab)
    selector.onEffectLifecyclePaused(firstTab)

    selector.onEffectLifecycleResumed(secondTab)

    assertThat(selector.selectedEffect).isSameInstanceAs(secondTab)
  }

  // endregion

  // region an activity first reported by a nav effect's registration

  @Test
  fun `an activity first reported as resumed by a nav effect's registration outranks one that resumed earlier`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home)
    val page = TrackedNavEffect("page", detail)

    selector.onEffectRegistered(page, lifecycleState = STARTED, newActivityState = RESUMED)

    assertThat(selector.selectedActivity).isSameInstanceAs(detail)
  }

  @Test
  fun `an activity first reported as created by a nav effect's registration isn't selected over a resumed one`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home)
    val page = TrackedNavEffect("page", detail)

    selector.onEffectRegistered(page, lifecycleState = STARTED, newActivityState = CREATED)

    assertThat(selector.selectedActivity).isSameInstanceAs(home)
  }

  @Test
  fun `an activity first reported as created by a nav effect's registration is selected over a paused one`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    val detailEffect = TrackedNavEffect("detail", detail)

    selector.onEffectRegistered(detailEffect, newActivityState = CREATED)
    selector.onBackStackUpdated(detailEffect)

    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)
  }

  // endregion

  // region another activity being created or resumed

  @Test
  fun `creating an activity without a nav effect deselects the nav effect of a paused activity`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)

    selector.onActivityCreated(detail)

    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `creating an activity while another activity is resumed doesn't select the created activity`() {
    selector.onActivityResumed(home)

    selector.onActivityCreated(detail)

    assertThat(selector.selectedActivity).isSameInstanceAs(home)
  }

  @Test
  fun `a resumed nav effect stays selected while an activity without one is resumed beside it`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)

    selector.onActivityCreated(detail)
    selector.onActivityResumed(detail)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)

    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isNull()
  }

  // endregion

  // region two resumed activities

  @Test
  fun `a nav effect in the activity that resumed last outranks a resumed one beside it`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityResumed(detail)

    val detailEffect = registerReadyNavEffect(detail)
    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)

    selector.onEffectUnregistered(detailEffect)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `arriving at a nav effect in one of two resumed activities selects that activity`() {
    selector.onActivityResumed(detail)
    selector.onActivityResumed(home)
    val firstPage = registerReadyNavEffect(home)
    val detailEffect = registerReadyNavEffect(detail)
    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)

    selector.onEffectLifecyclePaused(firstPage)
    val secondPage = registerReadyNavEffect(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(secondPage)

    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)
  }

  @Test
  fun `pausing one of two resumed activities selects the other`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityResumed(detail)
    registerReadyNavEffect(detail)

    selector.onActivityPaused(detail)

    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  // endregion

  // region destroying an activity

  @Test
  fun `destroying the selected activity deselects its nav effect before the nav effect is unregistered`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)

    selector.onActivityDestroying(home)
    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedEffect).isNull()

    selector.onEffectUnregistered(homeEffect)
    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `destroying the selected activity doesn't select an activity that paused earlier`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onActivityResumed(detail)
    selector.onActivityPaused(detail)

    selector.onActivityDestroying(detail)

    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `destroying an activity that isn't selected leaves the selected activity and nav effect unchanged`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onActivityResumed(detail)
    selector.onActivityPaused(detail)
    selector.onActivityResumed(home)

    selector.onActivityDestroying(detail)

    assertThat(selector.selectedActivity).isSameInstanceAs(home)
    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `destroying one of two resumed activities selects the other`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)
    selector.onActivityResumed(detail)
    registerReadyNavEffect(detail)

    // NavEventSource sends ActivityDestroying for a resumed Activity only if the Activity is the
    // stand-in of an unknown Activity: the stand-in's nav effect may be unregistered while the nav
    // effect is resumed.
    selector.onActivityDestroying(detail)

    assertThat(selector.selectedEffect).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `destroying a resumed activity doesn't select an activity that paused earlier`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onActivityResumed(detail)

    selector.onActivityDestroying(detail)

    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedEffect).isNull()
  }

  // endregion

  // region unregistering a nav effect

  @Test
  fun `unregistering the selected nav effect deselects it and leaves its activity selected`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)

    selector.onEffectUnregistered(homeEffect)

    assertThat(selector.selectedEffect).isNull()
    assertThat(selector.selectedActivity).isSameInstanceAs(home)
  }

  // endregion

  // region a nav effect pausing

  @Test
  fun `a fragment's nav effect that pauses while its activity stays resumed is deselected`() {
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)

    selector.onEffectLifecyclePaused(page)
    assertThat(selector.selectedEffect).isNull()

    selector.onActivityPaused(home)
    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `a later back stack update doesn't select a nav effect that was deselected when it paused`() {
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)
    selector.onEffectLifecyclePaused(page)
    selector.onActivityPaused(home)

    selector.onBackStackUpdated(page)

    assertThat(selector.selectedEffect).isNull()
  }

  @Test
  fun `a nav effect that pauses along with its activity stays selected`() {
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)

    selector.onEffectLifecyclePaused(page, hasActivityPaused = true)

    assertThat(selector.selectedEffect).isSameInstanceAs(page)
  }

  @Test
  fun `a nav effect that pauses along with its activity selects another resumed activity`() {
    selector.onActivityResumed(detail)
    registerReadyNavEffect(detail)
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)

    selector.onEffectLifecyclePaused(page, hasActivityPaused = true)

    assertThat(selector.selectedActivity).isSameInstanceAs(detail)
  }

  @Test
  fun `a nav effect that pauses along with an activity that isn't selected leaves the selected activity unchanged`() {
    selector.onActivityResumed(home)
    val page = registerReadyNavEffect(home)
    selector.onActivityPaused(home)
    selector.onActivityCreated(detail)

    selector.onEffectLifecyclePaused(page, hasActivityPaused = true)

    assertThat(selector.selectedActivity).isSameInstanceAs(detail)
  }

  @Test
  fun `the same nav effect stays selected while its activity goes to the background and back`() {
    selector.onActivityResumed(home)
    val list = registerReadyNavEffect(home)
    val pane = registerReadyNavEffect(home)

    selector.onActivityPaused(home)
    selector.onEffectLifecyclePaused(list)
    selector.onEffectLifecyclePaused(pane)
    assertThat(selector.selectedEffect).isSameInstanceAs(pane)

    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(list)
    assertThat(selector.selectedEffect).isSameInstanceAs(pane)
  }

  // endregion

  // region a nav effect in an overlay window

  @Test
  fun `a nav effect in an overlay window outranks one that resumes later beneath it`() {
    selector.onActivityResumed(home)
    val inOverlayWindow = registerReadyNavEffect(home, isInOverlayWindow = true)
    val beneath = registerReadyNavEffect(home, isLifecycleResumed = false)

    selector.onEffectLifecycleResumed(beneath)

    assertThat(selector.selectedEffect).isSameInstanceAs(inOverlayWindow)
  }

  @Test
  fun `a nav effect in an overlay window outranks one beneath it if both are updated before their activity resumes`() {
    selector.onActivityCreated(home)
    val inOverlayWindow =
      registerReadyNavEffect(home, isInOverlayWindow = true, isLifecycleResumed = false)
    val beneath = registerReadyNavEffect(home, isLifecycleResumed = false)
    assertThat(selector.selectedEffect).isSameInstanceAs(inOverlayWindow)

    selector.onActivityResumed(home)
    selector.onEffectLifecycleResumed(beneath)
    assertThat(selector.selectedEffect).isSameInstanceAs(inOverlayWindow)

    selector.onEffectLifecycleResumed(inOverlayWindow)
    assertThat(selector.selectedEffect).isSameInstanceAs(inOverlayWindow)
  }

  @Test
  fun `a nav effect in an overlay window isn't selected until its first back stack update`() {
    selector.onActivityResumed(home)
    val beneath = registerReadyNavEffect(home)
    val inOverlayWindow = TrackedNavEffect("owner", home, isInOverlayWindow = true)
    selector.onEffectRegistered(inOverlayWindow)
    selector.onEffectLifecycleResumed(inOverlayWindow)
    assertThat(selector.selectedEffect).isSameInstanceAs(beneath)

    selector.onBackStackUpdated(inOverlayWindow)

    assertThat(selector.selectedEffect).isSameInstanceAs(inOverlayWindow)
  }

  @Test
  fun `of two nav effects in different overlay windows, the one that resumed last is selected`() {
    selector.onActivityResumed(home)
    val first = registerReadyNavEffect(home, isInOverlayWindow = true, isLifecycleResumed = false)
    val second = registerReadyNavEffect(home, isInOverlayWindow = true)
    assertThat(selector.selectedEffect).isSameInstanceAs(second)

    selector.onEffectLifecycleResumed(first)

    assertThat(selector.selectedEffect).isSameInstanceAs(first)
  }

  @Test
  fun `a nav effect beneath an overlay window is selected once the overlay window's nav effect pauses`() {
    selector.onActivityResumed(home)
    val inOverlayWindow = registerReadyNavEffect(home, isInOverlayWindow = true)
    val beneath = registerReadyNavEffect(home)

    selector.onEffectLifecyclePaused(inOverlayWindow)

    assertThat(selector.selectedEffect).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav effect beneath an overlay window is selected once the overlay window's nav effect is unregistered`() {
    selector.onActivityResumed(home)
    val inOverlayWindow = registerReadyNavEffect(home, isInOverlayWindow = true)
    val beneath = registerReadyNavEffect(home)

    selector.onEffectUnregistered(inOverlayWindow)

    assertThat(selector.selectedEffect).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav effect in another activity is selected over one in an overlay window`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, isInOverlayWindow = true)
    selector.onActivityResumed(detail)

    val detailEffect = registerReadyNavEffect(detail)

    assertThat(selector.selectedEffect).isSameInstanceAs(detailEffect)
  }

  // endregion

  // region the result and the event line of handle()

  @Test
  fun `handle() - returns the nav effect selected after the event`() {
    selector.onActivityResumed(home)
    val homeEffect = TrackedNavEffect("HomeActivity#1", home)
    selector.onEffectRegistered(homeEffect, lifecycleState = RESUMED)

    val selected = selector.handle(NavEvent.BackStackUpdated(homeEffect))

    assertThat(selected).isSameInstanceAs(homeEffect)
  }

  @Test
  fun `handle() - returns null if no nav effect is selected after the event`() {
    selector.onActivityResumed(home)
    val homeEffect = registerReadyNavEffect(home)

    val selected = selector.handle(NavEvent.EffectUnregistered(homeEffect))

    assertThat(selected).isNull()
  }

  @Test
  fun `handle() - logs only the event and the selected nav effect if the nav effect's owner is its activity`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, ownerName = "HomeActivity#1")
    loggedLines.clear()

    selector.handle(NavEvent.ActivityPaused(home))

    assertThat(loggedLines)
      .containsExactly("HomeActivity#1 paused; selected: HomeActivity#1 effect")
  }

  @Test
  fun `handle() - logs the selected nav effect's activity in the event line if the owner isn't that activity`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, ownerName = "ListFragment#1")
    loggedLines.clear()

    selector.handle(NavEvent.ActivityPaused(home))

    assertThat(loggedLines)
      .containsExactly("HomeActivity#1 paused; selected: ListFragment#1 effect in HomeActivity#1")
  }

  @Test
  fun `handle() - logs the selected activity in the event line if no nav effect is registered in that activity`() {
    selector.handle(NavEvent.ActivityCreated(home))

    assertThat(loggedLines)
      .containsExactly(
        "HomeActivity#1 created; selected: none (no eligible nav effect in HomeActivity#1)",
      )
  }

  @Test
  fun `handle() - logs the selected activity in the event line if that activity's nav effect isn't eligible yet`() {
    selector.onActivityResumed(home)
    val homeEffect = TrackedNavEffect("HomeActivity#1", home)
    selector.onEffectRegistered(homeEffect)
    loggedLines.clear()

    selector.handle(NavEvent.EffectLifecycleResumed(homeEffect))

    assertThat(loggedLines)
      .containsExactly(
        "HomeActivity#1 effect resumed; selected: none (no eligible nav effect in HomeActivity#1)",
      )
  }

  @Test
  fun `handle() - logs in the event line that no activity is selected`() {
    selector.onActivityCreated(home)
    loggedLines.clear()

    selector.handle(NavEvent.ActivityDestroying(home))

    assertThat(loggedLines)
      .containsExactly("HomeActivity#1 being destroyed; selected: none (no selected Activity)")
  }

  @Test
  fun `handle() - logs the selected nav effect's activity in the event line, even if another activity resumed later`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, ownerName = "ListFragment#1")
    loggedLines.clear()

    selector.handle(NavEvent.ActivityResumed(detail))

    assertThat(loggedLines)
      .containsExactly(
        "DetailActivity#1 resumed; selected: ListFragment#1 effect in HomeActivity#1",
      )
  }

  @Test
  fun `handle() - logs which of an owner's nav effects each lifecycle event and back stack update is for`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, ownerName = "HomeActivity#1")
    val second = TrackedNavEffect("HomeActivity#1", home, numberInOwner = 2)
    selector.onEffectRegistered(second)
    loggedLines.clear()

    selector.handle(NavEvent.EffectLifecycleChanged(second, Lifecycle.Event.ON_START))
    selector.handle(NavEvent.BackStackUpdated(second))
    selector.handle(NavEvent.EffectLifecycleResumed(second))
    selector.handle(NavEvent.EffectLifecyclePaused(second, hasActivityPaused = true))

    assertThat(loggedLines)
      .containsExactly(
        "HomeActivity#1 effect 2 started; selected: HomeActivity#1 effect",
        "HomeActivity#1 effect 2 updating its back stack; selected: HomeActivity#1 effect",
        "HomeActivity#1 effect 2 resumed; selected: HomeActivity#1 effect 2",
        "HomeActivity#1 effect 2 paused; selected: HomeActivity#1 effect 2",
      )
      .inOrder()
  }

  @Test
  fun `handle() - logs an event line for a nav effect that was refused, leaving the selection unchanged`() {
    selector.onActivityResumed(home)
    registerReadyNavEffect(home, ownerName = "HomeActivity#1")
    loggedLines.clear()

    selector.handle(NavEvent.EffectRefused("Dialog#1"))

    assertThat(loggedLines)
      .containsExactly(
        "Dialog#1 effect not registered (owner already destroyed); selected: HomeActivity#1 effect",
      )
  }

  // endregion

  // region random orders of events

  @Test
  fun `in any order of events, the selected nav effect is registered and has nav state to publish`() {
    for (seed in 0 until RANDOM_RUNS) {
      val events = RandomNavEvents(seed)
      val selector = NavEffectSelector(decisionLog = {})

      repeat(RANDOM_EVENTS) {
        selector.handle(events.next())

        val selected = selector.selectedEffect
        if (selected != null) {
          assertWithMessage("%s", events).that(events.registeredEffects).contains(selected)
          assertWithMessage("%s", events).that(events.unregisteredEffects).doesNotContain(selected)
          assertWithMessage("%s", events).that(events.effectsWithNavState).contains(selected)
        }
      }
    }
  }

  // endregion

  /**
   * Registers a nav effect in [activity], resumes the nav effect unless [isLifecycleResumed] is
   * `false`, and then sends the nav effect's first back stack update.
   */
  private fun registerReadyNavEffect(
    activity: TrackedActivity,
    ownerName: String = "owner",
    isInOverlayWindow: Boolean = false,
    isLifecycleResumed: Boolean = true,
  ): TrackedNavEffect =
    TrackedNavEffect(ownerName, activity, isInOverlayWindow = isInOverlayWindow).also {
      selector.onEffectRegistered(it)
      if (isLifecycleResumed) {
        selector.onEffectLifecycleResumed(it)
      }
      selector.onBackStackUpdated(it)
    }

  /**
   * Random [NavEvent]s chosen by [seed], in orders that `NavEventSource` doesn't send, too, such as
   * a nav effect resuming after it's unregistered.
   *
   * The events follow `NavEventSource` in two respects:
   * - Each [NavEvent.EffectRegistered] registers a new nav effect, as `NavEventSource` never
   *   registers a nav effect twice.
   * - A nav effect whose Activity is unknown has a stand-in that only that nav effect belongs to.
   *   The only Activity event sent for the stand-in is a [NavEvent.ActivityDestroying], and it is
   *   sent just before each [NavEvent.EffectUnregistered] of the stand-in's nav effect.
   *
   * [toString] lists the events sent so far, to reproduce a failure.
   */
  private class RandomNavEvents(private val seed: Int) {

    private val random = Random(seed)
    private val activities = List(3) { i -> TrackedActivity("Activity#${i + 1}") }
    private val sent = mutableListOf<NavEvent>()

    /** The registered nav effects whose Activity is unknown, each of which has its own stand-in. */
    private val effectsInUnknownActivities = mutableSetOf<TrackedNavEffect>()

    /**
     * The [NavEvent.EffectUnregistered] of a nav effect whose Activity is unknown, to send next,
     * once the [NavEvent.ActivityDestroying] of the nav effect's stand-in has been sent.
     */
    private var pendingUnregistration: NavEvent.EffectUnregistered? = null

    val registeredEffects = mutableListOf<TrackedNavEffect>()
    val unregisteredEffects = mutableListOf<TrackedNavEffect>()

    /**
     * The nav effects that have nav state to publish, i.e., the nav effects for which at least one
     * [NavEvent.BackStackUpdated] has been sent.
     */
    val effectsWithNavState = mutableSetOf<TrackedNavEffect>()

    fun next(): NavEvent {
      val event = pendingUnregistration ?: nextEvent()
      if (event is NavEvent.EffectUnregistered) {
        pendingUnregistration = null
        unregisteredEffects += event.effect
      }
      if (event is NavEvent.BackStackUpdated) {
        effectsWithNavState += event.effect
      }
      sent += event
      return event
    }

    private fun nextEvent(): NavEvent {
      val effect = registeredEffects.randomOrNull(random)
      return when (if (effect == null) random.nextInt(6) else random.nextInt(12)) {
        0 -> NavEvent.ActivityCreated(randomActivity())
        1 -> NavEvent.ActivityResumed(randomActivity())
        2 -> NavEvent.ActivityPaused(randomActivity())
        3 -> NavEvent.ActivityDestroying(randomActivity())
        4 -> NavEvent.ActivityDestroyed(randomActivity())
        5 -> registerEffect()
        6 -> NavEvent.EffectLifecycleResumed(checkNotNull(effect))
        7 ->
          NavEvent.EffectLifecyclePaused(
            checkNotNull(effect),
            hasActivityPaused = random.nextBoolean(),
          )
        8 -> NavEvent.BackStackUpdated(checkNotNull(effect))
        9 -> NavEvent.EffectLifecycleChanged(checkNotNull(effect), Lifecycle.Event.ON_STOP)
        10 -> NavEvent.EffectRefused("refused")
        else -> unregisterEffect(checkNotNull(effect))
      }
    }

    private fun registerEffect(): NavEvent.EffectRegistered {
      val isActivityUnknown = random.nextInt(4) == 0
      val ownerName = "owner${registeredEffects.size + 1}"
      val effect =
        TrackedNavEffect(
          ownerName = ownerName,
          activity =
            if (isActivityUnknown) {
              TrackedActivity("$UNKNOWN_ACTIVITY_PREFIX$ownerName")
            } else {
              randomActivity()
            },
          isInOverlayWindow = random.nextInt(4) == 0,
        )
      registeredEffects += effect
      if (isActivityUnknown) {
        effectsInUnknownActivities += effect
      }
      return NavEvent.EffectRegistered(
        effect = effect,
        lifecycleState = listOf(CREATED, STARTED, RESUMED).random(random),
        newActivityState = listOf(null, CREATED, STARTED, RESUMED).random(random),
        navState = NoOpStagedNavState,
        scopes = mock<IScopes>(),
      )
    }

    /**
     * The first event of [effect]'s unregistration: its [NavEvent.EffectUnregistered], or, if
     * [effect]'s Activity is unknown, the [NavEvent.ActivityDestroying] of its stand-in, which the
     * [pendingUnregistration] must follow.
     */
    private fun unregisterEffect(effect: TrackedNavEffect): NavEvent {
      val unregistration = NavEvent.EffectUnregistered(effect)
      return if (effect in effectsInUnknownActivities) {
        pendingUnregistration = unregistration
        NavEvent.ActivityDestroying(effect.activity)
      } else {
        unregistration
      }
    }

    private fun randomActivity(): TrackedActivity = activities.random(random)

    override fun toString(): String =
      "seed $seed, events sent:\n" + sent.joinToString("\n") { "  ${it.logText}" }
  }

  private companion object {
    const val RANDOM_RUNS = 500
    const val RANDOM_EVENTS = 100
  }
}

// Each helper sends the NavEvent that the helper is named after.

private fun NavEffectSelector.onActivityCreated(activity: TrackedActivity) =
  handle(NavEvent.ActivityCreated(activity))

private fun NavEffectSelector.onActivityResumed(activity: TrackedActivity) =
  handle(NavEvent.ActivityResumed(activity))

private fun NavEffectSelector.onActivityPaused(activity: TrackedActivity) =
  handle(NavEvent.ActivityPaused(activity))

private fun NavEffectSelector.onActivityDestroying(activity: TrackedActivity) =
  handle(NavEvent.ActivityDestroying(activity))

private fun NavEffectSelector.onEffectRegistered(
  effect: TrackedNavEffect,
  lifecycleState: Lifecycle.State = CREATED,
  newActivityState: Lifecycle.State? = null,
) =
  handle(
    NavEvent.EffectRegistered(
      effect = effect,
      lifecycleState = lifecycleState,
      newActivityState = newActivityState,
      navState = NoOpStagedNavState,
      scopes = mock<IScopes>(),
    ),
  )

private fun NavEffectSelector.onEffectLifecycleResumed(effect: TrackedNavEffect) =
  handle(NavEvent.EffectLifecycleResumed(effect))

private fun NavEffectSelector.onEffectLifecyclePaused(
  effect: TrackedNavEffect,
  hasActivityPaused: Boolean = false,
) = handle(NavEvent.EffectLifecyclePaused(effect, hasActivityPaused))

private fun NavEffectSelector.onBackStackUpdated(effect: TrackedNavEffect) =
  handle(NavEvent.BackStackUpdated(effect))

private fun NavEffectSelector.onEffectUnregistered(effect: TrackedNavEffect) =
  handle(NavEvent.EffectUnregistered(effect))

private object NoOpStagedNavState : IStagedNavState {
  override fun publishTo(scope: IScope) = Unit

  override fun retryTransactionPublication(scope: IScope) = Unit

  override fun unpublishFrom(scope: IScope) = Unit

  override fun onUnregistered(scope: IScope?) = Unit
}
