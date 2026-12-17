package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.INITIALIZED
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
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Covers what [NavEventSource] does with each callback, including when one is missing or comes
 * late, when there's no scope, and when the host app's code throws.
 *
 * [NavRootSelectorTest] covers the policy on its own, and [NavStatePublishingGoldenTest] covers
 * whole scenarios.
 */
@Suppress("LargeClass")
class NavEventSourceTest {

  // region registration

  @Test
  fun `register() - returns no registration for a destroyed lifecycle and doesn't observe it`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(DESTROYED)

    val registration =
      fixture.eventSource.register(
        fixture.scopes,
        NavRootInfo(owner.lifecycle, activity = null, name = "root"),
        fixture.navState("root"),
      )

    assertThat(registration).isNull()
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
    assertThat(fixture.loggedLines)
      .containsExactly(
        "root not registered (its lifecycle is already destroyed); selected: no nav root in no Activity",
      )
  }

  @Test
  fun `register() - watches the activities of the nav root's application`() {
    val fixture = Fixture.create()

    fixture.register("root", fixture.activity(CREATED))

    assertThat(fixture.callbacks).hasSize(1)
  }

  @Test
  fun `register() - doesn't watch activities for a nav root in an unknown activity`() {
    val fixture = Fixture.create()

    fixture.registerInUnknownActivity("root", fixture.owner(CREATED))

    assertThat(fixture.callbacks).isEmpty()
  }

  @Test
  fun `register() - watches activities for a later nav root if an earlier one's activity has no application`() {
    val fixture = Fixture.create()
    fixture.register("detached", fixture.activity(CREATED, isAttached = false))

    fixture.register("root", fixture.activity(CREATED))

    assertThat(fixture.callbacks).hasSize(1)
  }

  @Test
  fun `register() - publishes nothing before the first back stack update`() {
    val fixture = Fixture.create()
    val home = fixture.activity(CREATED)
    val registration = fixture.register("home", home)

    home.start()
    home.resume()

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).isEmpty()
  }

  @Test
  fun `register() - ignores the lifecycle events that addObserver() replays`() {
    val fixture = Fixture.create()

    fixture.registerInUnknownActivity("root", fixture.owner(RESUMED))

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly("root#1 registered (RESUMED, in the unknown Activity of root#1)")
  }

  @Test
  fun `register() - names an unnamed nav root hosted by an activity after its window`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    for (isInDialogWindow in listOf(false, true, false)) {
      fixture.eventSource.register(
        fixture.scopes,
        NavRootInfo(
          fixture.owner(RESUMED).lifecycle,
          home.activity,
          isInDialogWindow = isInDialogWindow,
        ),
        fixture.navState("root"),
      )
    }

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly(
        "Fragment#1 registered (RESUMED, in HomeActivity)",
        "Dialog#1 registered (RESUMED, in HomeActivity)",
        "Fragment#2 registered (RESUMED, in HomeActivity)",
      )
      .inOrder()
  }

  @Test
  fun `register() - keeps the name given for a nav root hosted by an activity`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavRootInfo(
        fixture.owner(RESUMED).lifecycle,
        home.activity,
        isInDialogWindow = true,
        name = "PickerDialog",
      ),
      fixture.navState("picker"),
    )

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly("PickerDialog#1 registered (RESUMED, in HomeActivity)")
  }

  @Test
  fun `register() - names an unnamed nav root that is its activity NavRoot`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)

    fixture.eventSource.register(
      fixture.scopes,
      NavRootInfo(home.lifecycle, home.activity, isInDialogWindow = true),
      fixture.navState("home"),
    )

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly("NavRoot#1 registered (RESUMED, in HomeActivity)")
  }

  @Test
  fun `register() - throws without registering the nav root if addObserver() throws`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("addObserver failed")
    val lifecycle =
      mock<Lifecycle>().also {
        whenever(it.currentState).thenReturn(RESUMED)
        doThrow(failure).whenever(it).addObserver(any())
      }

    val thrown =
      assertFailsWith<IllegalStateException> {
        fixture.eventSource.register(
          fixture.scopes,
          NavRootInfo(lifecycle, activity = null, name = "root"),
          fixture.navState("root"),
        )
      }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(fixture.loggedLines).isEmpty()
  }

  // endregion

  // region the first back stack update

  @Test
  fun `a nav root in a created activity is published on its first back stack update`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(CREATED))

    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `a nav root in a paused activity that's still selected is published on its first back stack update`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val registration = fixture.register("home", home)
    home.pause()

    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `a nav root in an activity beneath the selected one isn't published on its first back stack update`() {
    val fixture = Fixture.create()
    val beneath = fixture.activity(STARTED)
    val beneathRoot = fixture.register("beneath", beneath)
    beneath.stop()
    val top = fixture.activity(RESUMED)
    val topRoot = fixture.registerReady("top", top)
    top.pause()

    beneath.start()
    beneathRoot.onBackStackUpdate()

    assertThat(topRoot.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish top")
  }

  @Test
  fun `a nav root in an activity beneath the selected one is published when that activity resumes`() {
    val fixture = Fixture.create()
    val beneath = fixture.activity(STARTED)
    val beneathRoot = fixture.register("beneath", beneath)
    beneath.stop()
    val top = fixture.activity(RESUMED)
    fixture.registerReady("top", top)
    beneathRoot.onBackStackUpdate()

    top.pause()
    beneath.start()
    beneath.resume()

    assertThat(beneathRoot.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly("publish top", "unpublish top", "publish beneath")
      .inOrder()
  }

  @Test
  fun `the nav root of an opening activity replaces that of the paused one`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()

    val detailRoot = fixture.registerReady("detail", fixture.activity(CREATED))

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(detailRoot.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly("publish home", "unpublish home", "publish detail")
      .inOrder()
  }

  @Test
  fun `an activity that isn't resumed doesn't replace the nav root of a resumed one`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))

    fixture.registerReady("detail", fixture.activity(STARTED))

    assertThat(homeRoot.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `an activity that isn't resumed replaces the nav root of a resumed one when it resumes`() {
    val fixture = Fixture.create()
    fixture.registerReady("home", fixture.activity(RESUMED))
    val detail = fixture.activity(STARTED)
    val detailRoot = fixture.registerReady("detail", detail)

    detail.resume()

    assertThat(detailRoot.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly("publish home", "unpublish home", "publish detail")
      .inOrder()
  }

  @Test
  fun `a resumed activity's nav root replaces that of another resumed one`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))

    val detailRoot = fixture.registerReady("detail", fixture.activity(RESUMED))

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(detailRoot.isPublished).isTrue()
  }

  @Test
  fun `the later of two nav roots with the same lifecycle replaces the earlier`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val first = fixture.registerReady("first", home)

    val second = fixture.registerReady("second", home)

    assertThat(first.isPublished).isFalse()
    assertThat(second.isPublished).isTrue()
  }

  @Test
  fun `a resumed fragment is published on its first back stack update`() {
    val fixture = Fixture.create()

    val registration =
      fixture.registerReady("list", fixture.activity(RESUMED), fixture.owner(RESUMED))

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish list")
  }

  @Test
  fun `a fragment that isn't resumed isn't published while its activity is`() {
    val fixture = Fixture.create()
    val pager = fixture.activity(RESUMED)
    val page = fixture.owner(STARTED)

    val registration = fixture.registerReady("page", pager, page)
    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).isEmpty()

    page.lifecycle.currentState = RESUMED
    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish page")
  }

  @Test
  fun `a fragment that isn't resumed is published while its activity isn't either`() {
    val fixture = Fixture.create()

    val registration =
      fixture.registerReady("list", fixture.activity(STARTED), fixture.owner(STARTED))

    assertThat(registration.isPublished).isTrue()
  }

  @Test
  fun `a fragment that isn't resumed is published if its activity has no lifecycle`() {
    val fixture = Fixture.create()

    val registration =
      fixture.registerReady("list", fixture.activityWithoutLifecycle(), fixture.owner(STARTED))

    assertThat(registration.isPublished).isTrue()
  }

  // endregion

  // region later back stack updates

  @Test
  fun `a later back stack update doesn't publish a nav root again`() {
    val fixture = Fixture.create()
    val registration = fixture.registerReady("home", fixture.activity(RESUMED))

    registration.onBackStackUpdate()

    assertThat(fixture.calls).containsExactly("publish home")
  }

  /**
   * `NavScopes` relies on this: publishing starts the nav transaction deferred until then, which
   * must not coincide with a back stack update that starts one of its own.
   */
  @Test
  fun `a later back stack update doesn't publish a nav root that isn't selected`() {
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
  fun `a later back stack update doesn't publish a nav root that another replaced`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))
    val detailRoot = fixture.registerReady("detail", fixture.activity(RESUMED))

    homeRoot.onBackStackUpdate()

    assertThat(detailRoot.isPublished).isTrue()
  }

  // endregion

  // region an activity going to the background and back

  @Test
  fun `a nav root stays published while its activity goes to the background and back`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val registration = fixture.registerReady("home", home)

    home.pause()
    home.stop()
    assertThat(registration.isPublished).isTrue()

    home.start()
    home.resume()
    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `a fragment stays published while its activity goes to the background and back`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val list = fixture.owner(RESUMED)
    fixture.registerReady("list", home, list)

    home.pause()
    list.lifecycle.currentState = CREATED
    home.stop()
    home.resume()
    list.lifecycle.currentState = RESUMED

    assertThat(fixture.calls).containsExactly("publish list")
  }

  @Test
  fun `a fragment stays published in the background if its activity has no lifecycle`() {
    val fixture = Fixture.create()
    val home = fixture.activityWithoutLifecycle()
    val list = fixture.owner(RESUMED)
    fixture.registerReady("list", home, list)

    fixture.callbacks.single().onActivityPaused(home)
    list.lifecycle.currentState = STARTED
    fixture.callbacks.single().onActivityResumed(home)
    list.lifecycle.currentState = RESUMED

    assertThat(fixture.calls).containsExactly("publish list")
  }

  /** As for a nav root in a Nav2 destination, whose lifecycle follows its Activity's. */
  @Test
  fun `a nav root that pauses before its paused activity's callback stays published`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val destination = fixture.owner(RESUMED)
    fixture.registerReady("destination", home, destination)

    home.pause(beforeCallback = { destination.lifecycle.currentState = STARTED })

    assertThat(fixture.calls).containsExactly("publish destination")
  }

  // endregion

  // region other activities

  @Test
  fun `an activity without a nav root opening unpublishes the paused one's`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()

    fixture.activity(CREATED)

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish home", "unpublish home").inOrder()
  }

  @Test
  fun `an activity without a nav root resuming unpublishes the paused one's`() {
    val fixture = Fixture.create()
    val settings = fixture.activity(STARTED)
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()

    settings.resume()

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish home", "unpublish home").inOrder()
  }

  @Test
  fun `an activity without a nav root opening beside a resumed one changes nothing`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))

    fixture.activity(CREATED)
    fixture.activity(RESUMED)

    assertThat(homeRoot.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `an activity whose nav root has had no back stack update resuming unpublishes the paused one's`() {
    val fixture = Fixture.create()
    val returning = fixture.activity(CREATED)
    fixture.register("returning", returning)
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()

    returning.resume()

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish home", "unpublish home").inOrder()
  }

  @Test
  fun `an activity whose fragment isn't resumed resuming unpublishes the paused one's nav root`() {
    val fixture = Fixture.create()
    val pager = fixture.activity(RESUMED)
    val preloaded = fixture.registerReady("preloaded", pager, fixture.owner(STARTED))
    pager.pause()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()

    pager.resume()

    assertThat(homeRoot.isPublished).isFalse()
    assertThat(preloaded.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish home", "unpublish home").inOrder()
  }

  @Test
  fun `going back replaces the closing activity's nav root in one step`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()
    val detail = fixture.activity(RESUMED)
    fixture.registerReady("detail", detail)
    home.stop()
    detail.pause()
    fixture.calls.clear()
    fixture.loggedLines.clear()

    // Android calls onActivityResumed before it dispatches ON_RESUME to the Activity's lifecycle.
    fixture.callbacks.single().onActivityResumed(home.activity)

    assertThat(homeRoot.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("unpublish detail", "publish home").inOrder()
    assertThat(fixture.loggedLines)
      .containsExactly(
        "HomeActivity resumed; selected: home#1 in HomeActivity",
        "  unpublish detail#1",
        "  publish home#1",
      )
      .inOrder()
  }

  @Test
  fun `unpublishing a nav root doesn't publish another in the same paused activity`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val list = fixture.registerReady("list", home, fixture.owner(RESUMED))
    val pane = fixture.registerReady("pane", home, fixture.owner(RESUMED))
    home.pause()

    fixture.activity(RESUMED)

    assertThat(list.isPublished).isFalse()
    assertThat(pane.isPublished).isFalse()
    assertThat(fixture.calls)
      .containsExactly("publish list", "unpublish list", "publish pane", "unpublish pane")
      .inOrder()
  }

  @Test
  fun `a nav root unpublished beneath another activity is published again when its activity resumes`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val list = fixture.owner(RESUMED)
    fixture.registerReady("list", home, list)
    home.pause()
    list.lifecycle.currentState = STARTED
    fixture.activity(RESUMED).pause()

    home.resume()

    assertThat(fixture.calls)
      .containsExactly("publish list", "unpublish list", "publish list")
      .inOrder()
  }

  @Test
  fun `pausing a nav root's activity publishes that of another activity that's still resumed`() {
    val fixture = Fixture.create()
    fixture.registerReady("older", fixture.activity(RESUMED))
    val recent = fixture.registerReady("recent", fixture.activity(RESUMED))
    fixture.register("not ready", fixture.activity(RESUMED))
    val top = fixture.activity(RESUMED)
    fixture.registerReady("top", top)

    top.pause()

    assertThat(recent.isPublished).isTrue()
    assertThat(fixture.calls.last()).isEqualTo("publish recent")
  }

  @Test
  fun `pausing a nav root's activity doesn't publish that of another paused one`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()
    val detail = fixture.activity(RESUMED)
    val detailRoot = fixture.registerReady("detail", detail)

    detail.pause()
    detail.stop()

    assertThat(detailRoot.isPublished).isTrue()
    assertThat(homeRoot.isPublished).isFalse()
  }

  @Test
  fun `the pause or destruction of an activity whose callbacks came before watching started changes nothing`() {
    val fixture = Fixture.create()
    fixture.registerReady("home", fixture.activity(RESUMED))
    val unseen = mock<Activity>()

    fixture.callbacks.single().onActivityPaused(unseen)
    fixture.callbacks.single().onActivityDestroyed(unseen)

    assertThat(fixture.calls).doesNotContain("unpublish home")
  }

  // endregion

  // region a fragment pausing in a resumed activity

  @Test
  fun `a fragment pausing in its resumed activity is unpublished`() {
    val fixture = Fixture.create()
    val page = fixture.owner(RESUMED)
    val registration = fixture.registerReady("page", fixture.activity(RESUMED), page)

    page.lifecycle.currentState = STARTED

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish page", "unpublish page").inOrder()
  }

  @Test
  fun `a fragment pausing in its resumed activity makes way for another that's resumed there`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val list = fixture.registerReady("list", home, fixture.owner(RESUMED))
    val pane = fixture.owner(RESUMED)
    fixture.registerReady("pane", home, pane)

    pane.lifecycle.currentState = STARTED

    assertThat(list.isPublished).isTrue()
  }

  // endregion

  // region a nav root in an unknown activity

  @Test
  fun `a nav root in an unknown activity stays published while it pauses and resumes`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(CREATED)
    val registration = fixture.registerInUnknownActivity("root", owner)
    registration.onBackStackUpdate()

    owner.lifecycle.currentState = RESUMED
    owner.lifecycle.currentState = CREATED
    owner.lifecycle.currentState = RESUMED

    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish root")
  }

  @Test
  fun `a paused nav root in an unknown activity is unpublished when an activity resumes`() {
    val fixture = Fixture.create()
    val settings = fixture.activity(CREATED)
    fixture.register("settings", settings)
    val owner = fixture.owner(RESUMED)
    val registration = fixture.registerInUnknownActivity("root", owner)
    registration.onBackStackUpdate()
    owner.lifecycle.currentState = STARTED

    settings.resume()

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("publish root", "unpublish root").inOrder()
  }

  @Test
  fun `a nav root in an unknown activity is published again when it resumes after another paused`() {
    val fixture = Fixture.create()
    val first = fixture.owner(RESUMED)
    val firstRoot = fixture.registerInUnknownActivity("first", first)
    firstRoot.onBackStackUpdate()
    first.lifecycle.currentState = STARTED
    val second = fixture.owner(RESUMED)
    fixture.registerInUnknownActivity("second", second).onBackStackUpdate()
    second.lifecycle.currentState = STARTED

    first.lifecycle.currentState = RESUMED

    assertThat(firstRoot.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly(
        "publish first",
        "unpublish first",
        "publish second",
        "unpublish second",
        "publish first",
      )
      .inOrder()
  }

  // endregion

  // region no scope

  @Test
  fun `without a scope, the first back stack update publishes nothing until a later one`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(RESUMED))

    fixture.withoutScope { registration.onBackStackUpdate() }
    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).isEmpty()

    registration.onBackStackUpdate()
    assertThat(registration.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("publish home")
  }

  @Test
  fun `without a scope, the published nav root stays published until the next event with one`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    val detail = fixture.activity(CREATED)
    val detailRoot = fixture.register("detail", detail)

    fixture.withoutScope {
      home.pause()
      detail.resume()
      detailRoot.onBackStackUpdate()
    }
    assertThat(homeRoot.isPublished).isTrue()

    home.stop()

    assertThat(detailRoot.isPublished).isTrue()
    assertThat(fixture.calls)
      .containsExactly("publish home", "unpublish home", "publish detail")
      .inOrder()
  }

  // endregion

  // region retrying the nav transaction when an activity is destroyed

  @Test
  fun `the published nav root's nav transaction is retried when another activity is destroyed`() {
    val fixture = Fixture.create()
    val closing = fixture.activity(STARTED, DetailActivity::class)
    fixture.registerReady("home", fixture.activity(RESUMED))
    fixture.calls.clear()

    closing.destroy()

    assertThat(fixture.calls).containsExactly("retry home")
    assertThat(fixture.loggedLines)
      .contains(
        "  retry the nav transaction of home#1 if the ui.load of DetailActivity blocked it",
      )
  }

  @Test
  fun `a published fragment's nav transaction isn't retried when its own activity is destroyed`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.registerReady("list", home, fixture.owner(RESUMED))
    home.pause()

    home.destroy()

    assertThat(fixture.calls.filter { it.startsWith("retry") }).isEmpty()
  }

  // endregion

  // region unregistering

  @Test
  fun `dispose() - unpublishes the nav root, then unregisters it`() {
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
  fun `dispose() - stops observing the lifecycle`() {
    val fixture = Fixture.create()
    val owner = fixture.owner(RESUMED)
    val registration = fixture.register("list", fixture.activity(RESUMED), owner)

    registration.dispose()

    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `dispose() - unregisters a nav root that was never published, passing the scope`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(CREATED))

    registration.dispose()

    assertThat(fixture.unregistered).containsExactly("home" to fixture.scope)
  }

  @Test
  fun `dispose() - unregisters the nav root without a scope if there's none`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(CREATED))

    fixture.withoutScope { registration.dispose() }

    assertThat(fixture.unregistered).containsExactly("home" to null)
  }

  @Test
  fun `dispose() - publishes no other nav root without a scope`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))
    val detailRoot = fixture.registerReady("detail", fixture.activity(RESUMED))
    fixture.calls.clear()

    fixture.withoutScope { detailRoot.dispose() }

    assertThat(detailRoot.isPublished).isFalse()
    assertThat(homeRoot.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("unregister detail")
  }

  @Test
  fun `dispose() - unregisters the nav root only once, even if its lifecycle is destroyed later`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val registration = fixture.register("home", home)

    registration.dispose()
    registration.dispose()
    home.pause()
    home.destroy()

    assertThat(fixture.unregistered).hasSize(1)
  }

  @Test
  fun `dispose() - keeps later back stack updates from publishing the nav root`() {
    val fixture = Fixture.create()
    val registration = fixture.register("home", fixture.activity(RESUMED))
    registration.dispose()

    registration.onBackStackUpdate()

    assertThat(registration.isPublished).isFalse()
    assertThat(fixture.calls).containsExactly("unregister home")
  }

  @Test
  fun `dispose() - publishes the nav root of another activity that's still resumed`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))
    val detailRoot = fixture.registerReady("detail", fixture.activity(RESUMED))

    detailRoot.dispose()

    assertThat(homeRoot.isPublished).isTrue()
    assertThat(fixture.calls.takeLast(3))
      .containsExactly("unpublish detail", "publish home", "unregister detail")
      .inOrder()
  }

  /** See "When the incoming nav root leaves early" in the package README. */
  @Test
  fun `dispose() - publishes the nav root of a paused activity only once that activity resumes`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    val homeRoot = fixture.registerReady("home", home)
    home.pause()
    val detail = fixture.activity(RESUMED)
    val detailRoot = fixture.registerReady("detail", detail)

    detailRoot.dispose()
    assertThat(homeRoot.isPublished).isFalse()

    detail.pause()
    home.resume()
    assertThat(homeRoot.isPublished).isTrue()
  }

  @Test
  fun `dispose() - leaves the published nav root of another activity alone`() {
    val fixture = Fixture.create()
    val homeRoot = fixture.registerReady("home", fixture.activity(RESUMED))
    val detail = fixture.activity(RESUMED)
    val detailRoot = fixture.registerReady("detail", detail)
    detail.pause()
    fixture.calls.clear()

    detailRoot.dispose()

    assertThat(homeRoot.isPublished).isTrue()
    assertThat(fixture.calls).containsExactly("unregister detail")
  }

  @Test
  fun `dispose() - unregisters a nav root whose nav state can't be unpublished`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    val list = fixture.owner(RESUMED)
    val home = fixture.activity(RESUMED)
    val registration = fixture.registerReady("list", home, list, onUnpublish = { throw failure })

    registration.dispose()

    assertThat(fixture.scopeFailures).containsExactly(failure)
    assertThat(registration.isPublished).isFalse()
    assertThat(list.lifecycle.observerCount).isEqualTo(0)
    assertThat(fixture.unregistered).containsExactly("list" to fixture.scope)

    fixture.calls.clear()
    fixture.registerReady("next", home, fixture.owner(RESUMED))
    assertThat(fixture.calls).containsExactly("publish next")
  }

  @Test
  fun `destroying a nav root's lifecycle unregisters it`() {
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

  // endregion

  // region decision log

  @Test
  fun `logs each event with the nav root selected after it, and what it changed in the scope`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.registerReady("home", home)
    home.pause()
    val detail = fixture.activity(CREATED, DetailActivity::class)
    val registration = fixture.registerReady("detail", detail)
    registration.dispose()

    assertThat(fixture.loggedLines)
      .containsExactly(
        "home#1 registered (RESUMED, in HomeActivity); selected: no nav root in HomeActivity",
        "home#1 updates its back stack; selected: home#1 in HomeActivity",
        "  publish home#1",
        "home#1 paused; selected: home#1 in HomeActivity",
        "HomeActivity paused; selected: home#1 in HomeActivity",
        "DetailActivity created; selected: no nav root in DetailActivity",
        "  unpublish home#1",
        "detail#1 registered (CREATED, in DetailActivity); selected: no nav root in DetailActivity",
        "detail#1 updates its back stack; selected: detail#1 in DetailActivity",
        "  publish detail#1",
        "detail#1 left; selected: no nav root in DetailActivity",
        "  unpublish detail#1",
      )
      .inOrder()
  }

  @Test
  fun `logs activity events while no nav root is registered`() {
    val fixture = Fixture.create()
    val home = fixture.activity(RESUMED)
    fixture.registerReady("home", home).dispose()
    home.pause()
    fixture.loggedLines.clear()

    home.destroy()

    assertThat(fixture.loggedLines)
      .containsExactly(
        "HomeActivity destroying; selected: no nav root in no Activity",
        "HomeActivity destroyed; selected: no nav root in no Activity",
      )
      .inOrder()
  }

  @Test
  fun `logs a nav root's creation, start, and stop`() {
    val fixture = Fixture.create()
    val list = fixture.owner(INITIALIZED)
    fixture.registerInUnknownActivity("list", list)

    list.lifecycle.currentState = STARTED
    list.lifecycle.currentState = CREATED

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly(
        "list#1 registered (INITIALIZED, in the unknown Activity of list#1)",
        "list#1 created",
        "list#1 started",
        "list#1 stopped",
      )
      .inOrder()
  }

  @Test
  fun `numbers the nav roots registered under each name, and names an unnamed one NavRoot`() {
    val fixture = Fixture.create()

    fixture.registerInUnknownActivity("root", fixture.owner(CREATED))
    fixture.registerInUnknownActivity("root", fixture.owner(CREATED))
    fixture.registerInUnknownActivity(name = null, fixture.owner(CREATED))

    assertThat(fixture.loggedLines.map { it.substringBefore(";") })
      .containsExactly(
        "root#1 registered (CREATED, in the unknown Activity of root#1)",
        "root#2 registered (CREATED, in the unknown Activity of root#2)",
        "NavRoot#1 registered (CREATED, in the unknown Activity of NavRoot#1)",
      )
      .inOrder()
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
  fun `in any sequence of signals, at most one nav state is published, and only a registered nav root's`() {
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
   * An Activity whose moves call back the publisher as Android would at [apiLevel]: see "Android
   * ordering assumptions" in the package README.
   */
  private class TestActivity(
    type: KClass<out ScenarioActivity>,
    application: Application?,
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
   * an Activity or a Fragment to an adjacent lifecycle state, or registers, updates, or disposes a
   * nav root with [fixture]'s event source.
   *
   * Activities move only as Android moves them, and a Fragment's lifecycle never goes past its
   * Activity's. Within those limits, the steps come in any order. They also cover nav roots in
   * unknown Activities and in Activities that aren't `LifecycleOwner`s, registering a destroyed nav
   * root, steps taken while there's no scope, a decision log that throws, and nav states that throw
   * while they're unpublished.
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

    /** Lifecycle owners of nav roots whose Activity is unknown, that haven't been destroyed. */
    private val unknownActivityOwners = mutableListOf<Labeled<TestOwner>>()

    private val roots = mutableListOf<Root>()

    /** The nav states of every nav root passed to `register()`, registered or not. */
    val navStates: List<Fixture.TestNavState>
      get() = roots.map { it.navState }

    /** The nav states of the nav roots that are registered and whose lifecycle isn't destroyed. */
    val registeredNavStates: List<Fixture.TestNavState>
      get() = roots.filter { it.isRegistered }.map { it.navState }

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
     * a kind first, so that kinds with many targets, e.g., back stack updates once many nav roots
     * have been registered, don't crowd out the others.
     */
    private fun availableActionKinds(): List<List<Pair<String, () -> Unit>>> {
      val (registered, unregistered) = roots.partition { it.isRegistered }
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
          registered.map { root ->
            "update the back stack of ${root.name}" to { root.onBackStackUpdate() }
          },
          registered.map { root -> "dispose ${root.name}" to { root.dispose() } },
          // NavScopes can still call a registration that's no longer registered.
          unregistered.flatMap { root ->
            listOf(
              "update the back stack of ${root.name}, which isn't registered" to
                {
                  root.onBackStackUpdate()
                },
              "dispose ${root.name}, which isn't registered" to { root.dispose() },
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
        registrations +=
          "register ${activity.label} as a nav root" to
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
                Labeled("Fragment${roots.size + 1}", fixture.owner(state.random(random)))
              fragments += fragment to activity.value
              register(fragment.label, activity.value.activity, fragment.value)
            }
      }
      registrations +=
        "register a nav root in an unknown Activity" to
          {
            val owner = Labeled("Unknown${roots.size + 1}", fixture.owner(randomLiveState()))
            unknownActivityOwners += owner
            register(owner.label, activity = null, owner.value)
          }
      registrations +=
        "register a nav root in an Activity that isn't a LifecycleOwner" to
          {
            val owner = Labeled("NoLifecycle${roots.size + 1}", fixture.owner(randomLiveState()))
            unknownActivityOwners += owner
            register(owner.label, fixture.activityWithoutLifecycle(), owner.value)
          }
      registrations +=
        "register a destroyed nav root" to
          {
            register("Destroyed${roots.size + 1}", activity = null, fixture.owner(DESTROYED))
          }
      return registrations
    }

    private fun randomLiveState(): Lifecycle.State =
      listOf(CREATED, STARTED, RESUMED).random(random)

    private fun register(label: String, activity: Activity?, owner: LifecycleOwner) {
      val name = "$label#${roots.size + 1}"
      val unpublishThrows = random.nextInt(5) == 0
      val navState =
        fixture.navState(name) {
          check(!unpublishThrows) { "A scope observer failed while $name was unpublished" }
        }
      val registration =
        fixture.eventSource.register(
          fixture.scopes,
          NavRootInfo(
            owner.lifecycle,
            activity,
            isInDialogWindow = random.nextInt(4) == 0,
            name = label,
          ),
          navState,
        )
      roots += Root(name, registration, navState, owner.lifecycle)
    }

    /** A value with the [label] it has in the steps. */
    private class Labeled<T>(val label: String, val value: T)

    private class Root(
      val name: String,
      val registration: NavRootRegistration?,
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

    val eventSource =
      NavEventSource(
        decisionLog = { line -> loggedLines += line() },
        apiLevel = apiLevel,
      )

    /** The options that [scopes] returns unless a test stubs them again. */
    val options = SentryOptions()

    val scope: IScope = Scope(options)

    private var providesScope = true

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options).thenReturn(options)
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

    /** Calls to the nav roots' staged nav state, e.g., "publish home", in order. */
    val calls = mutableListOf<String>()

    /** Names of the nav roots reported as unregistered, with the scope passed along. */
    val unregistered = mutableListOf<Pair<String, IScope?>>()

    /** The callbacks the publisher registered with the application. */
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
     * An Activity that has moved to [state], whose moves up to then reached the publisher unless it
     * isn't watching yet.
     */
    fun activity(
      state: Lifecycle.State,
      type: KClass<out ScenarioActivity> = HomeActivity::class,
      isAttached: Boolean = true,
    ): TestActivity {
      val application = if (isAttached) application else null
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
     * Records the calls made to it, and tracks whether it's published the same way `NavScopes`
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

    /** A nav root's registration, with whether its nav state is published. */
    class TestRegistration(
      private val registration: NavRootRegistration,
      private val navState: TestNavState,
    ) : NavRootRegistration by registration {

      val isPublished: Boolean
        get() = navState.isPublished
    }

    /**
     * Registers the nav root named [name] of [owner], i.e., [activity] itself or a Fragment in it,
     * without a back stack update.
     */
    fun register(
      name: String,
      activity: TestActivity,
      owner: LifecycleOwner = activity,
    ): TestRegistration = register(name, activity.activity, owner, navState(name))

    /** Like [register], followed by the nav root's first back stack update. */
    fun registerReady(
      name: String,
      activity: TestActivity,
      owner: LifecycleOwner = activity,
      onUnpublish: () -> Unit = { calls += "unpublish $name" },
    ): TestRegistration =
      register(name, activity.activity, owner, navState(name, onUnpublish)).also {
        it.onBackStackUpdate()
      }

    fun registerReady(
      name: String,
      activity: Activity,
      owner: LifecycleOwner,
    ): TestRegistration =
      register(name, activity, owner, navState(name)).also { it.onBackStackUpdate() }

    fun registerInUnknownActivity(name: String?, owner: LifecycleOwner): TestRegistration =
      register(name, activity = null, owner, navState(name ?: "unnamed"))

    private fun register(
      name: String?,
      activity: Activity?,
      owner: LifecycleOwner,
      navState: TestNavState,
    ): TestRegistration =
      TestRegistration(
        checkNotNull(
          eventSource.register(
            scopes,
            NavRootInfo(owner.lifecycle, activity, name = name),
            navState,
          ),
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
