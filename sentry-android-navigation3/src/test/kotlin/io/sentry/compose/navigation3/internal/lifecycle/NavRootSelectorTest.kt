package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import org.junit.Test
import org.mockito.kotlin.mock

class NavRootSelectorTest {

  private val selector = NavRootSelector(log = {}, next = { _, _ -> })
  private val home = TrackedActivity("Home")
  private val detail = TrackedActivity("Detail")

  @Test
  fun `a nav root isn't selected until it has nav state to publish`() {
    selector.onActivityResumed(home)
    val root = TrackedNavRoot("root", home)
    selector.onRootAdded(root)
    selector.onRootResumed(root)
    assertThat(selector.selectedRoot).isNull()

    selector.onRootReady(root)

    assertThat(selector.selectedRoot).isSameInstanceAs(root)
  }

  @Test
  fun `a nav root that isn't resumed is selected only if its activity isn't resumed either`() {
    selector.onActivityCreated(home)
    val early = root(home, isResumed = false)
    assertThat(selector.selectedRoot).isSameInstanceAs(early)

    selector.onActivityResumed(detail)
    val preloaded = root(detail, isResumed = false)
    assertThat(selector.selectedRoot).isNull()

    selector.onRootResumed(preloaded)
    assertThat(selector.selectedRoot).isSameInstanceAs(preloaded)
  }

  @Test
  fun `a nav root added while resumed is selected in its resumed activity`() {
    selector.onActivityResumed(home)
    val page = TrackedNavRoot("page", home)

    selector.onRootAdded(page, rootState = RESUMED)
    selector.onRootReady(page)

    assertThat(selector.selectedRoot).isSameInstanceAs(page)
  }

  @Test
  fun `a nav root that resumes in an activity whose resume wasn't reported selects that activity`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    val detailRoot = root(detail, isActivity = true, isResumed = false)
    assertThat(selector.selectedRoot).isSameInstanceAs(homeRoot)

    selector.onRootResumed(detailRoot)

    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)
  }

  @Test
  fun `an activity first reported as resumed by a nav root's addition is selected over one that resumed earlier`() {
    selector.onActivityResumed(home)
    root(home, isActivity = true)
    val page = TrackedNavRoot("page", detail)

    selector.onRootAdded(page, rootState = STARTED, newActivityState = RESUMED)

    assertThat(selector.selectedActivity).isSameInstanceAs(detail)
  }

  @Test
  fun `an activity first reported as created by a nav root's addition isn't selected over a resumed one`() {
    selector.onActivityResumed(home)
    root(home, isActivity = true)
    val page = TrackedNavRoot("page", detail)

    selector.onRootAdded(page, rootState = STARTED, newActivityState = CREATED)

    assertThat(selector.selectedActivity).isSameInstanceAs(home)
  }

  @Test
  fun `an activity first reported as created by a nav root's addition is selected over a paused one`() {
    selector.onActivityResumed(home)
    root(home, isActivity = true)
    selector.onActivityPaused(home)
    val detailRoot = TrackedNavRoot("detail", detail, isActivity = true)

    selector.onRootAdded(detailRoot, newActivityState = CREATED)
    selector.onRootReady(detailRoot)

    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)
  }

  @Test
  fun `an activity without a nav root has no selected root, even over one that has`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    selector.onActivityPaused(home)
    assertThat(selector.selectedRoot).isSameInstanceAs(homeRoot)

    selector.onActivityCreated(detail)

    assertThat(selector.selectedRoot).isNull()
  }

  @Test
  fun `a resumed nav root stays selected while an activity without one is resumed beside it`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)

    selector.onActivityCreated(detail)
    selector.onActivityResumed(detail)
    assertThat(selector.selectedRoot).isSameInstanceAs(homeRoot)

    selector.onActivityPaused(home)
    assertThat(selector.selectedRoot).isNull()
  }

  @Test
  fun `a nav root in the activity that resumed last outranks a resumed one beside it`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    selector.onActivityResumed(detail)

    val detailRoot = root(detail, isActivity = true)
    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)

    selector.onRootRemoved(detailRoot)
    assertThat(selector.selectedRoot).isSameInstanceAs(homeRoot)
  }

  @Test
  fun `arriving at a nav root in one of two resumed activities selects that activity`() {
    selector.onActivityResumed(detail)
    selector.onActivityResumed(home)
    val firstPage = root(home)
    val detailRoot = root(detail, isActivity = true)
    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)

    selector.onRootPaused(firstPage)
    val secondPage = root(home)
    assertThat(selector.selectedRoot).isSameInstanceAs(secondPage)

    selector.onActivityPaused(home)
    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)
  }

  @Test
  fun `pausing one of two resumed activities selects the other`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    selector.onActivityResumed(detail)
    root(detail, isActivity = true)

    selector.onActivityPaused(detail)

    assertThat(selector.selectedRoot).isSameInstanceAs(homeRoot)
  }

  @Test
  fun `destroying the selected activity doesn't select a stopped one beneath it`() {
    selector.onActivityResumed(home)
    root(home, isActivity = true)
    selector.onActivityPaused(home)
    selector.onActivityResumed(detail)
    selector.onActivityPaused(detail)

    selector.onActivityDestroyed(detail)

    assertThat(selector.selectedActivity).isNull()
    assertThat(selector.selectedRoot).isNull()
  }

  @Test
  fun `an activity stays selected once its only nav root is removed`() {
    selector.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)

    selector.onRootRemoved(homeRoot)

    assertThat(selector.selectedActivity).isSameInstanceAs(home)
  }

  @Test
  fun `an unknown activity is no longer selected once its nav root is removed`() {
    val unknown = TrackedActivity("the unknown Activity of root#1")
    val root = root(unknown, isActivity = true)
    selector.onRootPaused(root, hasActivityPaused = true)

    selector.onRootRemoved(root, isActivityUnknown = true)

    assertThat(selector.selectedActivity).isNull()
  }

  @Test
  fun `a nav root that pauses while its activity stays resumed is left`() {
    selector.onActivityResumed(home)
    val page = root(home)

    selector.onRootPaused(page)
    assertThat(selector.selectedRoot).isNull()

    selector.onActivityPaused(home)
    assertThat(selector.selectedRoot).isNull()
  }

  @Test
  fun `a nav root that pauses along with its activity stays selected`() {
    selector.onActivityResumed(home)
    val page = root(home)

    selector.onRootPaused(page, hasActivityPaused = true)

    assertThat(selector.selectedRoot).isSameInstanceAs(page)
  }

  @Test
  fun `a nav root that pauses along with its activity selects another resumed activity`() {
    selector.onActivityResumed(detail)
    root(detail, isActivity = true)
    selector.onActivityResumed(home)
    val page = root(home)

    selector.onRootPaused(page, hasActivityPaused = true)

    assertThat(selector.selectedActivity).isSameInstanceAs(detail)
  }

  @Test
  fun `the same nav root stays selected while its activity goes to the background and back`() {
    selector.onActivityResumed(home)
    val list = root(home)
    val pane = root(home)

    selector.onActivityPaused(home)
    selector.onRootPaused(list)
    selector.onRootPaused(pane)
    assertThat(selector.selectedRoot).isSameInstanceAs(pane)

    selector.onActivityResumed(home)
    selector.onRootResumed(list)
    assertThat(selector.selectedRoot).isSameInstanceAs(pane)
  }

  @Test
  fun `a nav root in a dialog window outranks one that arrives later beneath it`() {
    selector.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    val beneath = root(home)
    assertThat(selector.selectedRoot).isSameInstanceAs(dialog)

    selector.onRootPaused(dialog)

    assertThat(selector.selectedRoot).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav root that resumes beneath a dialog window isn't selected until it closes`() {
    selector.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    val beneath = root(home, isResumed = false)

    selector.onRootResumed(beneath)
    assertThat(selector.selectedRoot).isSameInstanceAs(dialog)

    selector.onRootRemoved(dialog)
    assertThat(selector.selectedRoot).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav root is selected over one in a dialog window that was left`() {
    selector.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    selector.onRootPaused(dialog)

    val root = root(home)

    assertThat(selector.selectedRoot).isSameInstanceAs(root)
  }

  @Test
  fun `a nav root in another activity is selected over one in a dialog window`() {
    selector.onActivityResumed(home)
    root(home, isInDialogWindow = true)
    selector.onActivityResumed(detail)

    val detailRoot = root(detail, isActivity = true)

    assertThat(selector.selectedRoot).isSameInstanceAs(detailRoot)
  }

  /** A nav root that has been added to [activity] and has nav state to publish. */
  private fun root(
    activity: TrackedActivity,
    isActivity: Boolean = false,
    isInDialogWindow: Boolean = false,
    isResumed: Boolean = true,
  ): TrackedNavRoot =
    TrackedNavRoot("root", activity, isActivity, isInDialogWindow).also {
      selector.onRootAdded(it)
      if (isResumed) {
        selector.onRootResumed(it)
      }
      selector.onRootReady(it)
    }
}

// Helpers that send, for each fact a test sets up, the NavEvent that NavEventSource would send.
// These helpers keep the names these tests used before the selector took events, e.g.,
// onRootReady sends BackStackUpdated.

private fun NavRootSelector.onActivityCreated(activity: TrackedActivity) =
  handle(NavEvent.ActivityCreated(activity))

private fun NavRootSelector.onActivityResumed(activity: TrackedActivity) =
  handle(NavEvent.ActivityResumed(activity))

private fun NavRootSelector.onActivityPaused(activity: TrackedActivity) =
  handle(NavEvent.ActivityPaused(activity))

private fun NavRootSelector.onActivityDestroyed(activity: TrackedActivity) =
  handle(NavEvent.ActivityDestroying(activity))

private fun NavRootSelector.onRootAdded(
  root: TrackedNavRoot,
  rootState: Lifecycle.State = CREATED,
  newActivityState: Lifecycle.State? = null,
) =
  handle(
    NavEvent.RootAdded(
      root = root,
      rootState = rootState,
      newActivityState = newActivityState,
      navState = NoOpStagedNavState,
      scopes = mock<IScopes>(),
    ),
  )

private fun NavRootSelector.onRootResumed(root: TrackedNavRoot) = handle(NavEvent.RootResumed(root))

private fun NavRootSelector.onRootPaused(root: TrackedNavRoot, hasActivityPaused: Boolean = false) =
  handle(NavEvent.RootPaused(root, hasActivityPaused))

private fun NavRootSelector.onRootReady(root: TrackedNavRoot) =
  handle(NavEvent.BackStackUpdated(root))

private fun NavRootSelector.onRootRemoved(
  root: TrackedNavRoot,
  isActivityUnknown: Boolean = false,
) = handle(NavEvent.RootRemoved(root, isActivityUnknown))

private object NoOpStagedNavState : IStagedNavState {
  override fun publishTo(scope: IScope) = Unit

  override fun retryTransactionPublication(scope: IScope) = Unit

  override fun unpublishFrom(scope: IScope) = Unit

  override fun onUnregistered(scope: IScope?) = Unit
}
