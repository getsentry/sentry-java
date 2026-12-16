package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class NavForegroundTest {

  private val foreground = NavForeground()
  private val home = NavActivity("Home")
  private val detail = NavActivity("Detail")

  @Test
  fun `an activity without a nav root has no front root, even over one that has`() {
    foreground.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    foreground.onActivityPaused(home)
    assertThat(foreground.frontRoot).isSameInstanceAs(homeRoot)

    foreground.onActivityCreated(detail)

    assertThat(foreground.frontRoot).isNull()
  }

  @Test
  fun `a resumed nav root stays in front while an activity without one is resumed beside it`() {
    foreground.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)

    foreground.onActivityCreated(detail)
    foreground.onActivityResumed(detail)
    assertThat(foreground.frontRoot).isSameInstanceAs(homeRoot)

    foreground.onActivityPaused(home)
    assertThat(foreground.frontRoot).isNull()
  }

  @Test
  fun `a nav root in the activity that resumed last is in front of a resumed one beside it`() {
    foreground.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    foreground.onActivityResumed(detail)

    val detailRoot = root(detail, isActivity = true)
    assertThat(foreground.frontRoot).isSameInstanceAs(detailRoot)

    foreground.onRootRemoved(detailRoot)
    assertThat(foreground.frontRoot).isSameInstanceAs(homeRoot)
  }

  @Test
  fun `arriving at a nav root in one of two resumed activities puts that activity in front`() {
    foreground.onActivityResumed(detail)
    foreground.onActivityResumed(home)
    val firstPage = root(home)
    val detailRoot = root(detail, isActivity = true)
    assertThat(foreground.frontRoot).isSameInstanceAs(detailRoot)

    foreground.onRootPaused(firstPage)
    val secondPage = root(home)
    assertThat(foreground.frontRoot).isSameInstanceAs(secondPage)

    foreground.onActivityPaused(home)
    assertThat(foreground.frontRoot).isSameInstanceAs(detailRoot)
  }

  @Test
  fun `pausing one of two resumed activities puts the other in front`() {
    foreground.onActivityResumed(home)
    val homeRoot = root(home, isActivity = true)
    foreground.onActivityResumed(detail)
    root(detail, isActivity = true)

    foreground.onActivityPaused(detail)

    assertThat(foreground.frontRoot).isSameInstanceAs(homeRoot)
  }

  @Test
  fun `destroying the front activity doesn't put a stopped one beneath it in front`() {
    foreground.onActivityResumed(home)
    root(home, isActivity = true)
    foreground.onActivityPaused(home)
    foreground.onActivityResumed(detail)
    foreground.onActivityPaused(detail)

    foreground.onActivityDestroyed(detail)

    assertThat(foreground.frontActivity).isNull()
    assertThat(foreground.frontRoot).isNull()
  }

  @Test
  fun `a nav root that pauses while its activity stays resumed is left`() {
    foreground.onActivityResumed(home)
    val page = root(home)

    foreground.onRootPaused(page)
    assertThat(foreground.frontRoot).isNull()

    foreground.onActivityPaused(home)
    assertThat(foreground.frontRoot).isNull()
  }

  @Test
  fun `the same nav root stays in front while its activity goes to the background and back`() {
    foreground.onActivityResumed(home)
    val list = root(home)
    val pane = root(home)

    foreground.onActivityPaused(home)
    foreground.onRootPaused(list)
    foreground.onRootPaused(pane)
    assertThat(foreground.frontRoot).isSameInstanceAs(pane)

    foreground.onActivityResumed(home)
    foreground.onRootResumed(list)
    assertThat(foreground.frontRoot).isSameInstanceAs(pane)
  }

  @Test
  fun `a nav root in a dialog window stays in front of one that arrives later beneath it`() {
    foreground.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    val beneath = root(home)
    assertThat(foreground.frontRoot).isSameInstanceAs(dialog)

    foreground.onRootPaused(dialog)

    assertThat(foreground.frontRoot).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav root that resumes beneath a dialog window doesn't come to the front until it closes`() {
    foreground.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    val beneath = root(home, isResumed = false)

    foreground.onRootResumed(beneath)
    assertThat(foreground.frontRoot).isSameInstanceAs(dialog)

    foreground.onRootRemoved(dialog)
    assertThat(foreground.frontRoot).isSameInstanceAs(beneath)
  }

  @Test
  fun `a nav root in a dialog window comes in front of the one beneath it`() {
    foreground.onActivityResumed(home)
    root(home)

    val dialog = root(home, isInDialogWindow = true)

    assertThat(foreground.frontRoot).isSameInstanceAs(dialog)
  }

  @Test
  fun `a nav root comes in front of one in a dialog window that was left`() {
    foreground.onActivityResumed(home)
    val dialog = root(home, isInDialogWindow = true)
    foreground.onRootPaused(dialog)

    val root = root(home)

    assertThat(foreground.frontRoot).isSameInstanceAs(root)
  }

  @Test
  fun `a nav root in another activity comes in front of one in a dialog window`() {
    foreground.onActivityResumed(home)
    root(home, isInDialogWindow = true)
    foreground.onActivityResumed(detail)

    val detailRoot = root(detail, isActivity = true)

    assertThat(foreground.frontRoot).isSameInstanceAs(detailRoot)
  }

  @Test
  fun `a nav root that isn't resumed is in front only if its activity isn't resumed either`() {
    foreground.onActivityCreated(home)
    val early = root(home, isResumed = false)
    assertThat(foreground.frontRoot).isSameInstanceAs(early)

    foreground.onActivityResumed(detail)
    val preloaded = root(detail, isResumed = false)
    assertThat(foreground.frontRoot).isNull()

    foreground.onRootResumed(preloaded)
    assertThat(foreground.frontRoot).isSameInstanceAs(preloaded)
  }

  @Test
  fun `a nav root isn't in front until it has nav state to publish`() {
    foreground.onActivityResumed(home)
    val root = NavRoot("root", home)
    foreground.onRootAdded(root)
    foreground.onRootResumed(root)
    assertThat(foreground.frontRoot).isNull()

    foreground.onRootReady(root)

    assertThat(foreground.frontRoot).isSameInstanceAs(root)
  }

  /** A nav root that has been added to [activity] and has nav state to publish. */
  private fun root(
    activity: NavActivity,
    isActivity: Boolean = false,
    isInDialogWindow: Boolean = false,
    isResumed: Boolean = true,
  ): NavRoot =
    NavRoot("root", activity, isActivity, isInDialogWindow).also {
      foreground.onRootAdded(it)
      if (isResumed) {
        foreground.onRootResumed(it)
      }
      foreground.onRootReady(it)
    }
}
