package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Lifecycle.State.CREATED
import androidx.lifecycle.Lifecycle.State.DESTROYED
import androidx.lifecycle.Lifecycle.State.RESUMED
import androidx.lifecycle.Lifecycle.State.STARTED
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@Suppress("LargeClass")
class NavLeaseCoordinatorTest {

  // region registration

  @Test
  fun `register() - returns no registration for a destroyed lifecycle and doesn't observe it`() {
    val fixture = Fixture.create()
    val navLeaseCoordinator = fixture.navLeaseCoordinator
    val owner = TestOwner(DESTROYED)

    val registration =
      navLeaseCoordinator.register(
        fixture.scopes,
        NavRootInfo(owner.lifecycle, activity = null),
        fixture.publisher("owner"),
      )

    assertThat(registration).isNull()
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `separate registrations for the same lifecycle don't share the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val first = fixture.acquireLease("first", owner)

    val second = fixture.acquireLease("second", owner)

    assertThat(first.hasLease).isFalse()
    assertThat(second.hasLease).isTrue()
  }

  @Test
  fun `register() - registers activity lifecycle callbacks with the host activity's application`() {
    val fixture = Fixture.create()

    fixture.register("owner", TestOwner(CREATED), host = fixture.hostActivity)

    assertThat(fixture.registeredActivityCallbacks).hasSize(1)
  }

  @Test
  fun `register() - registers activity lifecycle callbacks only once for several hosted candidates`() {
    val fixture = Fixture.create()
    fixture.register("first", TestOwner(CREATED), host = fixture.hostActivity)

    fixture.register("second", TestOwner(CREATED), host = fixture.coveringActivity)

    assertThat(fixture.registeredActivityCallbacks).hasSize(1)
  }

  @Test
  fun `register() - doesn't register activity lifecycle callbacks without a host activity`() {
    val fixture = Fixture.create()

    fixture.register("owner", TestOwner(CREATED))

    assertThat(fixture.registeredActivityCallbacks).isEmpty()
  }

  @Test
  fun `register() - registers activity lifecycle callbacks for a later host activity if an earlier one has no app`() {
    val fixture = Fixture.create()
    fixture.register("detached", TestOwner(CREATED), host = fixture.activity(application = null))

    fixture.register("owner", TestOwner(CREATED), host = fixture.hostActivity)

    assertThat(fixture.registeredActivityCallbacks).hasSize(1)
  }

  // endregion

  // region acquiring the nav lease on the first back stack update

  @Test
  fun `a created owner acquires the nav lease on its first back stack update`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `starting a created owner leaves it eligible to acquire the nav lease on its first back stack update`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    val registration = fixture.register("owner", owner)

    owner.lifecycle.currentState = STARTED
    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `restarting a stopped owner does not take the nav lease on its first back stack update`() {
    val fixture = Fixture.create()
    val owner = TestOwner(STARTED)
    val registration = fixture.register("owner", owner)
    owner.lifecycle.currentState = CREATED
    val incumbentOwner = TestOwner(RESUMED)
    val incumbent = fixture.acquireLease("incumbent", incumbentOwner)
    // The incumbent keeps the lease, but no longer blocks a first update from taking it.
    incumbentOwner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = STARTED
    registration.onBackStackUpdate()

    assertThat(incumbent.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent")
  }

  @Test
  fun `resuming an owner before its first back stack update leaves the nav lease unassigned`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    val registration = fixture.register("owner", owner)

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `resuming a stopped owner after its first back stack update transfers the nav lease`() {
    val fixture = Fixture.create()
    fixture.acquireLease("incumbent", TestOwner(RESUMED))
    val owner = TestOwner(STARTED)
    val registration = fixture.register("owner", owner)
    owner.lifecycle.currentState = CREATED
    registration.onBackStackUpdate()

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent", "owner").inOrder()
  }

  @Test
  fun `a paused owner cannot acquire the nav lease on its first back stack update`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.register("owner", owner)
    owner.lifecycle.currentState = STARTED

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `an owner that isn't resumed doesn't take the nav lease from a resumed leaseholder`() {
    val fixture = Fixture.create()
    val incumbent = fixture.acquireLease("incumbent", TestOwner(RESUMED))

    fixture.acquireLease("owner", TestOwner(STARTED))

    assertThat(incumbent.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent")
  }

  @Test
  fun `an owner kept from the nav lease by a resumed leaseholder acquires it when it resumes`() {
    val fixture = Fixture.create()
    fixture.acquireLease("incumbent", TestOwner(RESUMED))
    val owner = TestOwner(STARTED)
    val registration = fixture.acquireLease("owner", owner)

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent", "owner").inOrder()
  }

  /**
   * `NavScopes` relies on this: it starts a nav transaction deferred without the lease when the
   * lease is acquired, which must not coincide with a back stack update that starts a transaction
   * of its own.
   */
  @Test
  fun `an owner kept from the nav lease on its first back stack update doesn't take it on a later one`() {
    val fixture = Fixture.create()
    val incumbentOwner = TestOwner(RESUMED)
    val incumbent = fixture.acquireLease("incumbent", incumbentOwner)
    val registration = fixture.acquireLease("owner", TestOwner(STARTED))
    // The incumbent keeps the lease, but no longer blocks a first update from taking it.
    incumbentOwner.lifecycle.currentState = STARTED

    registration.onBackStackUpdate()

    assertThat(incumbent.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent")
  }

  @Test
  fun `an owner that isn't resumed takes the nav lease from a paused leaseholder`() {
    val fixture = Fixture.create()
    val incumbentOwner = TestOwner(RESUMED)
    fixture.acquireLease("incumbent", incumbentOwner)
    incumbentOwner.lifecycle.currentState = STARTED

    val registration = fixture.acquireLease("owner", TestOwner(CREATED))

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `an owner that isn't resumed takes the nav lease from a stopped leaseholder`() {
    val fixture = Fixture.create()
    val incumbentOwner = TestOwner(RESUMED)
    fixture.acquireLease("incumbent", incumbentOwner)
    incumbentOwner.lifecycle.currentState = CREATED

    val registration = fixture.acquireLease("owner", TestOwner(CREATED))

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent", "owner").inOrder()
  }

  @Test
  fun `a resumed owner takes the nav lease from a resumed leaseholder`() {
    val fixture = Fixture.create()
    fixture.acquireLease("incumbent", TestOwner(RESUMED))

    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `a non-resumed owner doesn't acquire the nav lease on its first update while its host activity is resumed`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val registration = fixture.register("owner", TestOwner(STARTED), host = host)

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `an owner kept from the nav lease by its resumed host activity acquires it when it resumes`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val owner = TestOwner(STARTED)
    val registration = fixture.acquireLease("owner", owner, host = host)

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `a non-resumed owner doesn't take the nav lease from a paused leaseholder while its host activity is resumed`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val incumbentOwner = TestOwner(RESUMED)
    val incumbent = fixture.acquireLease("incumbent", incumbentOwner)
    incumbentOwner.lifecycle.currentState = STARTED

    fixture.acquireLease("owner", TestOwner(STARTED), host = host)

    assertThat(incumbent.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent")
  }

  @Test
  fun `a non-resumed owner acquires the nav lease on its first update while its host activity isn't resumed`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(STARTED).lifecycle)
    val registration = fixture.register("owner", TestOwner(STARTED), host = host)

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `a non-resumed owner acquires the nav lease on its first update if its host activity isn't a lifecycle owner`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(STARTED), host = fixture.hostActivity)

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `a resumed owner acquires the nav lease on its first back stack update while its host activity is resumed`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val registration = fixture.register("owner", TestOwner(RESUMED), host = host)

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `acquiring the nav lease unpublishes the previous publisher's nav state before publishing its own`() {
    val fixture = Fixture.create()
    val calls = mutableListOf<String>()
    fixture.acquireLease(
      "previous",
      TestOwner(RESUMED),
      publisher =
        fixture.publisher(
          "previous",
          onPublishTo = { calls += "publish previous" },
          onUnpublishFrom = { calls += "unpublish previous" },
        ),
    )
    val incoming =
      fixture.register(
        "incoming",
        TestOwner(RESUMED),
        fixture.publisher(
          "incoming",
          onPublishTo = { calls += "publish incoming" },
          onUnpublishFrom = { calls += "unpublish incoming" },
        ),
      )

    incoming.onBackStackUpdate()

    assertThat(calls)
      .containsExactly("publish previous", "unpublish previous", "publish incoming")
      .inOrder()
  }

  @Test
  fun `regaining the nav lease doesn't unpublish the owner's own published nav state`() {
    val fixture = Fixture.create()
    fixture.acquireLease("previous", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    fixture.withoutScope { owner.lifecycle.currentState = STARTED }
    fixture.unpublished.clear()

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("previous", "owner", "owner").inOrder()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `releasing the nav lease leaves the owner's published nav state in place`() {
    val fixture = Fixture.create()
    fixture.acquireLease("previous", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    fixture.unpublished.clear()

    fixture.withoutScope { owner.lifecycle.currentState = STARTED }

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).isEmpty()
  }

  /**
   * The coordinator records the incoming owner as the publisher before calling into the scope, so
   * unpublishing that throws mid-handoff doesn't strand the incoming owner's nav state: the next
   * handoff still unpublishes it.
   */
  @Test
  fun `if unpublishing throws during a handoff, the next handoff unpublishes the new leaseholder's nav state`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    fixture.acquireLease(
      "first",
      TestOwner(RESUMED),
      publisher = fixture.publisher("first", onUnpublishFrom = { throw failure }),
    )
    val second = fixture.register("second", TestOwner(RESUMED))

    val thrown = assertThrows(IllegalStateException::class.java) { second.onBackStackUpdate() }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(second.hasLease).isTrue()

    fixture.acquireLease("third", TestOwner(RESUMED))

    assertThat(fixture.unpublished).containsExactly("second")
  }

  @Test
  fun `later back stack updates do not republish nav state or reclaim the nav lease`() {
    val fixture = Fixture.create()
    val first = fixture.acquireLease("first", TestOwner(RESUMED))
    val second = fixture.acquireLease("second", TestOwner(RESUMED))

    first.onBackStackUpdate()

    assertThat(second.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("first", "second").inOrder()
  }

  @Test
  fun `a back stack update skipped by configureScope doesn't acquire the nav lease`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))

    fixture.withoutScope { registration.onBackStackUpdate() }

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `a back stack update skipped by configureScope doesn't count as the first back stack update`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))
    fixture.withoutScope { registration.onBackStackUpdate() }

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  // endregion

  // region dialog windows

  @Test
  fun `an owner beneath a resumed dialog leaseholder takes the nav lease until the frame ends`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()

    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    assertThat(registration.hasLease).isTrue()
    assertThat(dialog.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("dialog", "owner").inOrder()
  }

  @Test
  fun `the nav lease goes back to the dialog when the frame ends`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.endFrame()

    assertThat(dialog.hasLease).isTrue()
    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("dialog", "owner", "dialog").inOrder()
  }

  @Test
  fun `the nav lease stays with the owner if the dialog pauses before the frame ends`() {
    val fixture = Fixture.create()
    val dialogOwner = TestOwner(RESUMED)
    fixture.acquireDialogLease(dialogOwner)
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    dialogOwner.lifecycle.currentState = STARTED
    fixture.endFrame()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `the nav lease stays with the owner if the dialog leaves before the frame ends`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    dialog.dispose()
    fixture.endFrame()

    assertThat(registration.hasLease).isTrue()
    assertThat(dialog.hasLease).isFalse()
  }

  @Test
  fun `the nav lease isn't handed back if it moved on before the frame ends`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)
    val other = fixture.acquireLease("other", TestOwner(RESUMED), host = fixture.coveringActivity)

    fixture.endFrame()

    assertThat(other.hasLease).isTrue()
    assertThat(dialog.hasLease).isFalse()
  }

  @Test
  fun `the nav lease isn't handed back without a scope`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.withoutScope { fixture.endFrame() }

    assertThat(registration.hasLease).isTrue()
    assertThat(dialog.hasLease).isFalse()
  }

  @Test
  fun `an owner beneath a resumed dialog leaseholder doesn't take the nav lease when it resumes`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    val owner = TestOwner(STARTED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)

    owner.lifecycle.currentState = RESUMED

    assertThat(dialog.hasLease).isTrue()
    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("dialog")
  }

  @Test
  fun `an owner beneath a dialog acquires the nav lease when the dialog pauses`() {
    val fixture = Fixture.create()
    val dialogOwner = TestOwner(RESUMED)
    fixture.acquireDialogLease(dialogOwner)
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)
    fixture.endFrame()

    dialogOwner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `an owner beneath a dialog acquires the nav lease when the dialog leaves`() {
    val fixture = Fixture.create()
    val dialog = fixture.acquireDialogLease()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)
    fixture.endFrame()

    dialog.dispose()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `a dialog owner takes the nav lease from a resumed leaseholder beneath it`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    val dialog = fixture.acquireDialogLease()
    fixture.endFrame()

    assertThat(dialog.hasLease).isTrue()
  }

  @Test
  fun `an owner keeps the nav lease it takes from a dialog leaseholder that isn't resumed`() {
    val fixture = Fixture.create()
    val dialogOwner = TestOwner(RESUMED)
    fixture.acquireDialogLease(dialogOwner)
    dialogOwner.lifecycle.currentState = STARTED

    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)
    fixture.endFrame()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `an owner in another activity keeps the nav lease it takes from a dialog leaseholder`() {
    val fixture = Fixture.create()
    fixture.acquireDialogLease()

    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.coveringActivity)
    fixture.endFrame()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `an owner whose host activity is unknown keeps the nav lease it takes from a dialog leaseholder`() {
    val fixture = Fixture.create()
    fixture.acquireDialogLease()

    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))
    fixture.endFrame()

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `handing the nav lease back to a dialog traces why`() {
    val fixture = Fixture.create()
    fixture.acquireDialogLease()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.endFrame()

    assertThat(fixture.trace)
      .containsAtLeast(
        "  lease: dialog#1 → owner#1 (until this frame ends, as dialog#1 is in a dialog window " +
          "above owner#1)",
        "the frame of owner#1's first back stack update ended",
        "  lease: owner#1 → dialog#1 (dialog#1 is in a dialog window above owner#1)",
      )
      .inOrder()
  }

  // endregion

  // region pausing

  @Test
  fun `pausing the leaseholder hands the nav lease to the most recently resumed owner that's still resumed`() {
    val fixture = Fixture.create()
    fixture.acquireLease("older", TestOwner(RESUMED))
    val recent = fixture.acquireLease("recent", TestOwner(RESUMED))
    val incomingOwner = TestOwner(RESUMED)
    fixture.acquireLease("incoming", incomingOwner)

    incomingOwner.lifecycle.currentState = STARTED

    assertThat(recent.hasLease).isTrue()
    assertThat(fixture.published.last()).isEqualTo("recent")
  }

  @Test
  fun `pausing the leaseholder keeps the nav lease when other eligible owners are only paused`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED
    val incomingOwner = TestOwner(RESUMED)
    val incoming = fixture.acquireLease("incoming", incomingOwner)

    incomingOwner.lifecycle.currentState = STARTED

    assertThat(incoming.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner", "incoming").inOrder()
  }

  @Test
  fun `a displaced paused owner regains the nav lease when it resumes`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED
    val incomingOwner = TestOwner(RESUMED)
    fixture.acquireLease("incoming", incomingOwner)
    incomingOwner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner", "incoming", "owner").inOrder()
  }

  @Test
  fun `pausing the leaseholder skips a resumed owner without a back stack update`() {
    val fixture = Fixture.create()
    val eligible = fixture.acquireLease("eligible", TestOwner(RESUMED))
    val uninitialized = fixture.register("uninitialized", TestOwner(RESUMED))
    val incomingOwner = TestOwner(RESUMED)
    fixture.acquireLease("incoming", incomingOwner)

    incomingOwner.lifecycle.currentState = STARTED

    assertThat(eligible.hasLease).isTrue()
    assertThat(uninitialized.hasLease).isFalse()
  }

  @Test
  fun `pausing the only eligible owner keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `pausing the only eligible owner without a scope keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)

    fixture.withoutScope { owner.lifecycle.currentState = STARTED }

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `resuming a paused leaseholder does not republish its nav state`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  // endregion

  // region stopping

  /**
   * A real lifecycle pauses before it stops, so the leaseholder here is an owner that acquired the
   * lease without ever resuming, and the other owner resumes without a scope, which records the
   * resume without restoring its lease.
   */
  @Test
  fun `stopping the leaseholder restores a resumed owner`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    previousOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(STARTED)
    fixture.acquireLease("owner", owner)
    fixture.withoutScope { previousOwner.lifecycle.currentState = RESUMED }

    owner.lifecycle.currentState = CREATED

    assertThat(previous.hasLease).isTrue()
    assertThat(fixture.published.last()).isEqualTo("previous")
  }

  @Test
  fun `stopping the only eligible owner keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = CREATED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `stopping the only eligible owner without a scope keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    fixture.withoutScope { owner.lifecycle.currentState = STARTED }

    fixture.withoutScope { owner.lifecycle.currentState = CREATED }

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `stopping the leaseholder doesn't hand the nav lease to a paused owner`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    previousOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = CREATED

    assertThat(registration.hasLease).isTrue()
    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
    assertThat(fixture.unpublished).containsExactly("previous")
  }

  @Test
  fun `a paused owner passed over when the leaseholder stopped gets the nav lease when it resumes`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    previousOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = CREATED

    previousOwner.lifecycle.currentState = RESUMED

    assertThat(previous.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("previous", "owner", "previous").inOrder()
  }

  @Test
  fun `restarting a stopped leaseholder keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = CREATED

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner")
  }

  @Test
  fun `stopping an owner excludes it from later nav lease fallback`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))
    previousOwner.lifecycle.currentState = CREATED

    registration.dispose()

    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
  }

  // endregion

  // region lifecycle events without a scope

  @Test
  fun `resuming without a scope keeps the owner eligible for nav lease fallback`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    val registration = fixture.acquireLease("owner", owner)
    val incomingOwner = TestOwner(RESUMED)
    fixture.acquireLease("incoming", incomingOwner)
    fixture.withoutScope { owner.lifecycle.currentState = RESUMED }

    incomingOwner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
  }

  @Test
  fun `resuming without a scope does not transfer the nav lease`() {
    val fixture = Fixture.create()
    val incumbent = fixture.acquireLease("incumbent", TestOwner(RESUMED))
    val owner = TestOwner(STARTED)
    val registration = fixture.register("owner", owner)
    owner.lifecycle.currentState = CREATED
    registration.onBackStackUpdate()

    fixture.withoutScope { owner.lifecycle.currentState = RESUMED }

    assertThat(incumbent.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("incumbent")
  }

  @Test
  fun `pausing the leaseholder without a scope releases the nav lease without publishing a fallback`() {
    val fixture = Fixture.create()
    val previous = fixture.acquireLease("previous", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)

    fixture.withoutScope { owner.lifecycle.currentState = STARTED }

    assertThat(registration.hasLease).isFalse()
    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
  }

  /**
   * A real lifecycle pauses before it stops, so the leaseholder here is an owner that acquired the
   * lease without ever resuming, and the other owner resumes without a scope, which records the
   * resume without restoring its lease.
   */
  @Test
  fun `stopping the leaseholder without a scope releases the nav lease without publishing a fallback`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    previousOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(STARTED)
    val registration = fixture.acquireLease("owner", owner)
    fixture.withoutScope { previousOwner.lifecycle.currentState = RESUMED }

    fixture.withoutScope { owner.lifecycle.currentState = CREATED }

    assertThat(registration.hasLease).isFalse()
    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
  }

  // endregion

  // region lease withdrawal when another Activity covers the leaseholder

  @Test
  fun `another activity being pre-created while the leaseholder is paused withdraws the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityPreCreated(fixture.coveringActivity, null)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `another activity being created while the leaseholder is paused withdraws the lease and unpublishes nav state`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityCreated(fixture.coveringActivity, null)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `another activity being created while the leaseholder is resumed keeps the nav lease`() {
    val fixture = Fixture.create()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.activityCallbacks.onActivityCreated(fixture.coveringActivity, null)

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `another activity being created while the leaseholder is paused traces the withdrawal`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.trace.clear()

    fixture.activityCallbacks.onActivityCreated(fixture.coveringActivity, null)

    assertThat(fixture.trace)
      .containsExactly(
        "${fixture.coveringActivity.debugName} created",
        "  lease: owner#1 → none (owner#1 isn't resumed, and " +
          "${fixture.coveringActivity.debugName} is taken to cover it)",
        "  unpublish owner#1",
      )
      .inOrder()
  }

  @Test
  fun `another activity resuming while the leaseholder is paused withdraws the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `another activity resuming while the leaseholder is stopped withdraws the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = CREATED

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `another activity resuming while the leaseholder is resumed keeps the nav lease`() {
    val fixture = Fixture.create()
    val registration =
      fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `another activity resuming while the leaseholder is paused traces the withdrawal`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.trace.clear()

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(fixture.trace)
      .containsAtLeast(
        "${fixture.coveringActivity.debugName} resumed",
        "  lease: owner#1 → none (owner#1 isn't resumed, and " +
          "${fixture.coveringActivity.debugName} is taken to cover it)",
      )
      .inOrder()
  }

  @Test
  fun `another activity resuming while the leaseholder is resumed traces nothing`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)
    fixture.trace.clear()

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(fixture.trace).isEmpty()
  }

  @Test
  fun `an activity nav root resuming while the leaseholder is paused takes the nav lease without a withdrawal`() {
    val fixture = Fixture.create()
    val returnedTo = TestOwner(RESUMED)
    val returnedToActivity = fixture.lifecycleOwnerActivity(returnedTo.lifecycle)
    val returnedToRegistration =
      fixture.acquireLease("returnedTo", returnedTo, host = returnedToActivity)
    returnedTo.lifecycle.currentState = STARTED
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    returnedTo.lifecycle.currentState = CREATED
    owner.lifecycle.currentState = STARTED

    // Android calls back onActivityResumed before dispatching ON_RESUME to the Activity's
    // lifecycle.
    fixture.activityCallbacks.onActivityResumed(returnedToActivity)

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).containsExactly("returnedTo")
    assertThat(fixture.trace)
      .contains(
        "  lease kept: owner#1 (${returnedToActivity.debugName} hosts a nav root, which takes " +
          "the lease when it resumes)",
      )

    returnedTo.lifecycle.currentState = RESUMED

    assertThat(returnedToRegistration.hasLease).isTrue()
    assertThat(fixture.unpublished).containsExactly("returnedTo", "owner").inOrder()
    assertThat(fixture.trace.filter { "withdrawn" in it }).isEmpty()
  }

  @Test
  fun `an activity nav root that hasn't applied a back stack update resuming withdraws the nav lease`() {
    val fixture = Fixture.create()
    val returnedTo = TestOwner(CREATED)
    val returnedToActivity = fixture.lifecycleOwnerActivity(returnedTo.lifecycle)
    fixture.register("returnedTo", returnedTo, host = returnedToActivity)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(returnedToActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `an activity hosting a fragment nav root resuming while the leaseholder is paused withdraws the nav lease`() {
    val fixture = Fixture.create()
    val activityOwner = TestOwner(RESUMED)
    val hostingActivity = fixture.lifecycleOwnerActivity(activityOwner.lifecycle)
    // A Fragment page that isn't resumed applies its first update without acquiring the lease.
    fixture.acquireLease("page", TestOwner(STARTED), host = hostingActivity)
    activityOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(hostingActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `the leaseholder's host activity resuming keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(fixture.hostActivity)

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `another activity resuming keeps the nav lease of a leaseholder whose host activity is unknown`() {
    val fixture = Fixture.create()
    fixture.register("hosted", TestOwner(CREATED), host = fixture.hostActivity)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `another activity resuming without a leaseholder doesn't unpublish any nav state`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `withdrawing the nav lease doesn't hand it to another paused owner`() {
    val fixture = Fixture.create()
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner, host = fixture.hostActivity)
    previousOwner.lifecycle.currentState = STARTED
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    assertThat(registration.hasLease).isFalse()
    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
  }

  @Test
  fun `a withdrawn owner reacquires the nav lease and republishes its nav state when it resumes`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    owner.lifecycle.currentState = RESUMED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner", "owner")
  }

  @Test
  fun `an owner acquiring the nav lease after a withdrawal doesn't unpublish the withdrawn owner's nav state again`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)

    val covering =
      fixture.acquireLease("covering", TestOwner(CREATED), host = fixture.coveringActivity)

    assertThat(covering.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("owner", "covering").inOrder()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `withdrawing the nav lease without a scope releases it but leaves its nav state published`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED

    fixture.withoutScope {
      fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)
    }

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `acquiring the nav lease after a withdrawal without a scope unpublishes the withdrawn owner's nav state`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.withoutScope {
      fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)
    }

    fixture.acquireLease("covering", TestOwner(CREATED), host = fixture.coveringActivity)

    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `if unpublishing throws during a withdrawal, the lease is released and the nav state isn't unpublished again`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    var unpublishAttempts = 0
    val owner = TestOwner(RESUMED)
    val registration =
      fixture.acquireLease(
        "owner",
        owner,
        publisher =
          fixture.publisher(
            "owner",
            onUnpublishFrom = {
              unpublishAttempts++
              throw failure
            },
          ),
        host = fixture.hostActivity,
      )
    owner.lifecycle.currentState = STARTED

    val thrown =
      assertThrows(IllegalStateException::class.java) {
        fixture.activityCallbacks.onActivityResumed(fixture.coveringActivity)
      }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(registration.hasLease).isFalse()

    val covering = fixture.acquireLease("covering", TestOwner(CREATED))

    assertThat(covering.hasLease).isTrue()
    assertThat(unpublishAttempts).isEqualTo(1)
  }

  // endregion

  // region retrying nav transaction publication when an Activity is destroyed

  @Test
  fun `another activity being post-destroyed retries the leaseholder's transaction publication`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.activityCallbacks.onActivityPostDestroyed(fixture.coveringActivity)

    assertThat(fixture.retried).containsExactly("owner")
  }

  /** Unit tests run against a stubbed `Build.VERSION.SDK_INT` of 0, i.e., below API 29. */
  @Test
  fun `below API 29, another activity being destroyed retries the leaseholder's transaction publication`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.activityCallbacks.onActivityDestroyed(fixture.coveringActivity)

    assertThat(fixture.retried).containsExactly("owner")
  }

  @Test
  fun `the leaseholder's host activity being destroyed doesn't retry its transaction publication`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.trace.clear()

    fixture.activityCallbacks.onActivityPostDestroyed(fixture.hostActivity)

    assertThat(fixture.retried).isEmpty()
    assertThat(fixture.trace)
      .containsExactly(
        "${fixture.hostActivity.debugName} destroyed",
        "  owner#1 doesn't retry its nav transaction (${fixture.hostActivity.debugName} hosts it)",
      )
      .inOrder()
  }

  @Test
  fun `an activity being destroyed without a leaseholder retries no transaction publication`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = fixture.hostActivity)
    owner.lifecycle.currentState = STARTED
    fixture.activityCallbacks.onActivityCreated(fixture.coveringActivity, null)

    fixture.activityCallbacks.onActivityPostDestroyed(fixture.coveringActivity)

    assertThat(fixture.retried).isEmpty()
  }

  @Test
  fun `an activity being destroyed without a scope retries no transaction publication`() {
    val fixture = Fixture.create()
    fixture.acquireLease("owner", TestOwner(RESUMED), host = fixture.hostActivity)

    fixture.trace.clear()

    fixture.withoutScope {
      fixture.activityCallbacks.onActivityPostDestroyed(fixture.coveringActivity)
    }

    assertThat(fixture.retried).isEmpty()
    assertThat(fixture.trace).contains("  owner#1 doesn't retry its nav transaction (no scope)")
  }

  // endregion

  // region lease withdrawal when the leaseholder pauses within a resumed Activity

  @Test
  fun `pausing the leaseholder while its host activity is resumed withdraws the lease and unpublishes nav state`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = host)

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `pausing the leaseholder while its host activity is resumed traces the withdrawal`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = host)
    fixture.trace.clear()

    owner.lifecycle.currentState = STARTED

    assertThat(fixture.trace)
      .containsExactly(
        "owner#1 paused",
        "  lease: owner#1 → none (owner#1 paused while ${host.debugName} stays resumed)",
        "  unpublish owner#1",
      )
      .inOrder()
  }

  @Test
  fun `pausing the leaseholder while its host activity is paused traces that it keeps the lease`() {
    val fixture = Fixture.create()
    val hostOwner = TestOwner(RESUMED)
    val host = fixture.lifecycleOwnerActivity(hostOwner.lifecycle)
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = host)
    hostOwner.lifecycle.currentState = STARTED
    fixture.trace.clear()

    owner.lifecycle.currentState = STARTED

    assertThat(fixture.trace)
      .containsExactly(
        "owner#1 paused",
        "  lease kept: owner#1 (no other nav root is resumed, and ${host.debugName} paused)",
      )
      .inOrder()
  }

  @Test
  fun `pausing the leaseholder while its host activity is paused keeps the nav lease`() {
    val fixture = Fixture.create()
    val hostOwner = TestOwner(RESUMED)
    val host = fixture.lifecycleOwnerActivity(hostOwner.lifecycle)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = host)
    hostOwner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `pausing a leaseholder that observes its host activity's own lifecycle keeps the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val host = fixture.lifecycleOwnerActivity(owner.lifecycle)
    val registration = fixture.acquireLease("owner", owner, host = host)

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `pausing the leaseholder keeps the nav lease if its host activity isn't a lifecycle owner`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = fixture.hostActivity)

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `pausing the leaseholder within its resumed host activity hands the nav lease to a resumed owner`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val other = fixture.acquireLease("other", TestOwner(RESUMED), host = host)
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = host)

    owner.lifecycle.currentState = STARTED

    assertThat(other.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("other", "owner", "other").inOrder()
  }

  @Test
  fun `pausing a leaseholder whose host is paused keeps the lease from a resumed owner in the same activity`() {
    val fixture = Fixture.create()
    val hostOwner = TestOwner(RESUMED)
    val host = fixture.lifecycleOwnerActivity(hostOwner.lifecycle)
    val other = fixture.acquireLease("other", TestOwner(RESUMED), host = host)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = host)
    hostOwner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isTrue()
    assertThat(other.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("other", "owner").inOrder()
  }

  @Test
  fun `pausing a leaseholder whose host is paused hands the lease to a resumed owner in another activity`() {
    val fixture = Fixture.create()
    val otherHost = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val other = fixture.acquireLease("other", TestOwner(RESUMED), host = otherHost)
    val hostOwner = TestOwner(RESUMED)
    val host = fixture.lifecycleOwnerActivity(hostOwner.lifecycle)
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner, host = host)
    hostOwner.lifecycle.currentState = STARTED

    owner.lifecycle.currentState = STARTED

    assertThat(other.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("other", "owner", "other").inOrder()
  }

  // endregion

  // region unregistering

  @Test
  fun `disposing the leaseholder unpublishes its published nav state and releases the nav lease`() {
    val fixture = Fixture.create()
    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))

    registration.dispose()

    assertThat(fixture.unpublished).containsExactly("owner")
    assertThat(registration.hasLease).isFalse()
  }

  @Test
  fun `destroying an owner's lifecycle unregisters its candidate`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)

    owner.lifecycle.currentState = DESTROYED

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
    assertThat(fixture.unregistered).containsExactly("owner" to fixture.scope)
  }

  @Test
  fun `disposing a former leaseholder preserves the current owner's published nav state`() {
    val fixture = Fixture.create()
    val previous = fixture.acquireLease("previous", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    owner.lifecycle.currentState = STARTED
    fixture.unpublished.clear()

    registration.dispose()

    assertThat(previous.hasLease).isTrue()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `disposing an owner whose nav state is still published without the nav lease unpublishes it`() {
    val fixture = Fixture.create()
    val previous = fixture.acquireLease("previous", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner)
    fixture.withoutScope { owner.lifecycle.currentState = STARTED }
    fixture.published.clear()
    fixture.unpublished.clear()

    registration.dispose()

    assertThat(fixture.unpublished).containsExactly("owner")
    assertThat(fixture.published).isEmpty()
    assertThat(previous.hasLease).isFalse()
  }

  @Test
  fun `disposing the leaseholder hands the nav lease to the most recently resumed eligible owner`() {
    val fixture = Fixture.create()
    val olderOwner = TestOwner(RESUMED)
    fixture.acquireLease("older", olderOwner)
    olderOwner.lifecycle.currentState = STARTED
    val previousOwner = TestOwner(RESUMED)
    val previous = fixture.acquireLease("previous", previousOwner)
    previousOwner.lifecycle.currentState = STARTED
    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))

    registration.dispose()

    assertThat(previous.hasLease).isTrue()
    assertThat(fixture.published.last()).isEqualTo("previous")
    assertThat(fixture.unpublished).containsExactly("older", "previous", "owner").inOrder()
  }

  @Test
  fun `disposing the leaseholder without a scope releases the nav lease`() {
    val fixture = Fixture.create()
    val previous = fixture.acquireLease("previous", TestOwner(RESUMED))
    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))
    fixture.unpublished.clear()

    fixture.withoutScope { registration.dispose() }

    assertThat(registration.hasLease).isFalse()
    assertThat(previous.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("previous", "owner").inOrder()
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `disposing the leaseholder forgets the owner when unpublishing its nav state throws`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    val owner = TestOwner(RESUMED)
    val registration =
      fixture.acquireLease(
        "owner",
        owner,
        publisher = fixture.publisher("owner", onUnpublishFrom = { throw failure }),
      )

    val thrown = assertThrows(IllegalStateException::class.java) { registration.dispose() }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(registration.hasLease).isFalse()

    fixture.published.clear()
    owner.lifecycle.currentState = STARTED
    owner.lifecycle.currentState = RESUMED
    fixture.acquireLease("incoming", TestOwner(RESUMED))

    assertThat(fixture.published).containsExactly("incoming")
    assertThat(fixture.unpublished).isEmpty()
  }

  @Test
  fun `disposing an owner before its first back stack update keeps it from acquiring the nav lease`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(RESUMED))
    registration.dispose()

    registration.onBackStackUpdate()

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `dispose() - notifies the nav state that it was unregistered after unpublishing it`() {
    val fixture = Fixture.create()
    val calls = mutableListOf<String>()
    val registration =
      fixture.acquireLease(
        "owner",
        TestOwner(RESUMED),
        publisher =
          fixture.publisher(
            "owner",
            onUnpublishFrom = { calls += "unpublish" },
            onUnregistered = { calls += "unregistered" },
          ),
      )

    registration.dispose()

    assertThat(calls).containsExactly("unpublish", "unregistered").inOrder()
  }

  @Test
  fun `dispose() - passes the scope to the nav state's onUnregistered`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))

    registration.dispose()

    assertThat(fixture.unregistered).containsExactly("owner" to fixture.scope)
  }

  @Test
  fun `dispose() - passes no scope to the nav state's onUnregistered when configureScope skips it`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))

    fixture.withoutScope { registration.dispose() }

    assertThat(fixture.unregistered).containsExactly("owner" to null)
  }

  @Test
  fun `dispose() - notifies the nav state once with the scope when unpublishing it throws`() {
    val fixture = Fixture.create()
    val failure = IllegalStateException("unpublish failed")
    val registration =
      fixture.acquireLease(
        "owner",
        TestOwner(RESUMED),
        publisher = fixture.publisher("owner", onUnpublishFrom = { throw failure }),
      )

    val thrown = assertThrows(IllegalStateException::class.java) { registration.dispose() }

    assertThat(thrown).isSameInstanceAs(failure)
    assertThat(fixture.unregistered).containsExactly("owner" to fixture.scope)
  }

  @Test
  fun `dispose() - notifies the nav state only once when called again`() {
    val fixture = Fixture.create()
    val registration = fixture.register("owner", TestOwner(CREATED))
    registration.dispose()

    registration.dispose()

    assertThat(fixture.unregistered).hasSize(1)
  }

  @Test
  fun `dispose() - notifies the nav state only once when its lifecycle is destroyed afterward`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.register("owner", owner)
    registration.dispose()

    owner.lifecycle.currentState = DESTROYED

    assertThat(fixture.unregistered).hasSize(1)
  }

  @Test
  fun `dispose() - stops observing the lifecycle`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val registration = fixture.register("owner", owner)

    registration.dispose()

    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  // endregion

  // region tracing

  @Test
  fun `traces a nav root taking the lease from another on its first back stack update`() {
    val fixture = Fixture.create()
    val first = TestOwner(RESUMED)
    fixture.acquireLease("first", first)
    first.lifecycle.currentState = STARTED
    fixture.trace.clear()

    fixture.acquireLease("second", TestOwner(CREATED))

    assertThat(fixture.trace)
      .containsExactly(
        "second#1 registered (CREATED, in an unknown Activity)",
        "second#1 applied its first back stack update",
        "  lease: first#1 → second#1",
        "  unpublish first#1",
        "  publish second#1",
      )
      .inOrder()
  }

  @Test
  fun `traces why a nav root beside a resumed leaseholder doesn't take the lease`() {
    val fixture = Fixture.create()
    fixture.acquireLease("current", TestOwner(RESUMED))
    fixture.trace.clear()

    fixture.acquireLease("preloaded", TestOwner(STARTED))

    assertThat(fixture.trace)
      .contains(
        "  no lease for preloaded#1 (it isn't resumed, while the leaseholder, current#1, is; it " +
          "takes the lease when it resumes)",
      )
  }

  @Test
  fun `traces why a resumed nav root without a back stack update doesn't take the lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    fixture.register("owner", owner)
    fixture.trace.clear()

    owner.lifecycle.currentState = RESUMED

    assertThat(fixture.trace)
      .containsExactly(
        "owner#1 started",
        "owner#1 resumed",
        "  no lease for owner#1 (it hasn't applied its first back stack update)",
      )
      .inOrder()
  }

  @Test
  fun `traces the leaseholder handing off the lease when it leaves the composition`() {
    val fixture = Fixture.create()
    fixture.acquireLease("other", TestOwner(RESUMED))
    val registration = fixture.acquireLease("owner", TestOwner(RESUMED))
    fixture.trace.clear()

    registration.dispose()

    assertThat(fixture.trace)
      .containsExactly(
        "owner#1 left the composition",
        "  unpublish owner#1",
        "  lease: owner#1 → other#1 (other#1 is the nav root that resumed most recently)",
        "  publish other#1",
      )
      .inOrder()
  }

  @Test
  fun `traces the leaseholder releasing the lease when it's destroyed without a successor`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("owner", owner)
    fixture.trace.clear()

    owner.lifecycle.currentState = DESTROYED

    assertThat(fixture.trace)
      .containsAtLeast(
        "owner#1 destroyed",
        "  unpublish owner#1",
        "  lease: owner#1 → none (no other nav root can take it)",
      )
      .inOrder()
  }

  @Test
  fun `a nav root takes the lease on its first back stack update while tracing throws`() {
    val fixture = Fixture.create()
    val first = TestOwner(RESUMED)
    val firstRegistration = fixture.acquireLease("first", first)
    first.lifecycle.currentState = STARTED
    fixture.traceThrows = true

    val second = fixture.acquireLease("second", TestOwner(CREATED))

    assertThat(firstRegistration.hasLease).isFalse()
    assertThat(second.hasLease).isTrue()
    assertThat(fixture.unpublished).containsExactly("first")
    assertThat(fixture.published).containsExactly("first", "second").inOrder()
  }

  @Test
  fun `the leaseholder hands off the lease when it leaves the composition while tracing throws`() {
    val fixture = Fixture.create()
    val other = fixture.acquireLease("other", TestOwner(RESUMED))
    val owner = fixture.acquireLease("owner", TestOwner(RESUMED))
    fixture.traceThrows = true

    owner.dispose()

    assertThat(other.hasLease).isTrue()
    assertThat(fixture.unpublished).containsExactly("other", "owner").inOrder()
    assertThat(fixture.published).containsExactly("other", "owner", "other").inOrder()
  }

  @Test
  fun `the leaseholder withdraws the lease when it pauses in a resumed activity while tracing throws`() {
    val fixture = Fixture.create()
    val host = fixture.lifecycleOwnerActivity(TestOwner(RESUMED).lifecycle)
    val owner = TestOwner(RESUMED)
    val registration = fixture.acquireLease("owner", owner, host = host)
    fixture.traceThrows = true

    owner.lifecycle.currentState = STARTED

    assertThat(registration.hasLease).isFalse()
    assertThat(fixture.unpublished).containsExactly("owner")
  }

  @Test
  fun `traces a nav root that isn't registered because its lifecycle is destroyed`() {
    val fixture = Fixture.create()

    fixture.navLeaseCoordinator.register(
      fixture.scopes,
      NavRootInfo(TestOwner(DESTROYED).lifecycle, activity = null, name = "owner"),
      fixture.publisher("owner"),
    )

    assertThat(fixture.trace)
      .containsExactly("nav root owner not registered (its lifecycle is already destroyed)")
  }

  @Test
  fun `numbers the nav roots registered under each name, and names an unnamed one NavRoot`() {
    val fixture = Fixture.create()
    fixture.register("owner", TestOwner(CREATED))
    fixture.register("owner", TestOwner(CREATED))
    val unnamed = TestOwner(CREATED)
    fixture.navLeaseCoordinator.register(
      fixture.scopes,
      NavRootInfo(unnamed.lifecycle, activity = null),
      fixture.publisher("unnamed"),
    )

    assertThat(fixture.trace)
      .containsExactly(
        "owner#1 registered (CREATED, in an unknown Activity)",
        "owner#2 registered (CREATED, in an unknown Activity)",
        "NavRoot#1 registered (CREATED, in an unknown Activity)",
      )
      .inOrder()
  }

  // endregion

  /**
   * A [LifecycleOwner] whose lifecycle starts in [initialState] and can be moved through states by
   * setting [LifecycleRegistry.currentState], which dispatches the events in between.
   */
  private class TestOwner(initialState: Lifecycle.State) : LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply {
        // A lifecycle must be created before it can be destroyed.
        currentState = CREATED
        currentState = initialState
      }
  }

  private class Fixture private constructor() {
    /** Lines the coordinator traced, in order. */
    val trace = mutableListOf<String>()

    /** Whether tracing throws, as a host app's logger can, instead of recording to [trace]. */
    var traceThrows = false

    /** Actions the coordinator posted to the main thread, which [endFrame] runs. */
    private val posted = mutableListOf<() -> Unit>()

    val navLeaseCoordinator =
      NavLeaseCoordinator(
        tracer = { _, line ->
          check(!traceThrows) { "The host app's logger failed" }
          trace += line()
        },
        postToMainThread = { posted += it },
      )

    /** Runs the actions the coordinator posted to the main thread, in order. */
    fun endFrame() {
      while (posted.isNotEmpty()) {
        posted.removeAt(0)()
      }
    }

    /**
     * Registers a candidate named `dialog` in a dialog window of [hostActivity] and applies its
     * first back stack update.
     */
    fun acquireDialogLease(owner: TestOwner = TestOwner(RESUMED)): NavLeaseRegistration =
      acquireLease("dialog", owner, host = hostActivity, inDialogWindow = true)

    // Shared by scope and scopes, as in production.
    private val options = SentryOptions()

    val scope = Scope(options)

    /** Whether [scopes] runs `configureScope` callbacks; when false, it skips them. */
    private var providesScope = true

    val scopes =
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

    /** Names of the nav states published, in publication order. */
    val published = mutableListOf<String>()

    /** Names of the nav states unpublished, in the order they were unpublished. */
    val unpublished = mutableListOf<String>()

    /** Names of the nav states asked to retry publishing their nav transactions, in order. */
    val retried = mutableListOf<String>()

    /** Names of the nav states notified of unregistration, with the scope they were given. */
    val unregistered = mutableListOf<Pair<String, IScope?>>()

    /**
     * `LifecycleRegistry` holds its owner weakly and throws once it's collected, so the fixture
     * keeps registered owners alive for the test.
     */
    private val owners = mutableListOf<LifecycleOwner>()

    /**
     * Publisher named [name] that, by default, records its publication in [published], its
     * transaction publication retries in [retried], its unpublishing in [unpublished], and its
     * unregistration in [unregistered].
     */
    fun publisher(
      name: String,
      onPublishTo: (IScope) -> Unit = { published += name },
      onRetryTransactionPublication: (IScope) -> Unit = { retried += name },
      onUnpublishFrom: (IScope) -> Unit = { unpublished += name },
      onUnregistered: (IScope?) -> Unit = { unregistered += name to it },
    ): INavStatePublisher =
      FakeNavStatePublisher(
        onPublishTo,
        onRetryTransactionPublication,
        onUnpublishFrom,
        onUnregistered,
      )

    /** The application of [hostActivity] and [coveringActivity]. */
    val application = mock<Application>()

    /** Activity lifecycle callbacks registered with [application], in registration order. */
    val registeredActivityCallbacks = mutableListOf<ActivityLifecycleCallbacks>()

    /** The activity lifecycle callbacks the coordinator registered with [application]. */
    val activityCallbacks: ActivityLifecycleCallbacks
      get() = registeredActivityCallbacks.single()

    /** An Activity of [application] that hosts candidates. */
    val hostActivity: Activity = activity(application)

    /** Another Activity of [application], which can cover [hostActivity]. */
    val coveringActivity: Activity = activity(application)

    init {
      doAnswer {
          registeredActivityCallbacks += it.arguments[0] as ActivityLifecycleCallbacks
          null
        }
        .whenever(application)
        .registerActivityLifecycleCallbacks(any())
    }

    /** An Activity whose application is [application], or that has none given `null`. */
    fun activity(application: Application?): Activity =
      mock<Activity>().also { whenever(it.application).thenReturn(application) }

    /** An Activity of [application] that's a [LifecycleOwner] of [lifecycle]. */
    fun lifecycleOwnerActivity(lifecycle: Lifecycle): Activity =
      mock<Activity>(extraInterfaces = arrayOf(LifecycleOwner::class)).also {
        whenever(it.application).thenReturn(application)
        whenever((it as LifecycleOwner).lifecycle).thenReturn(lifecycle)
      }

    /**
     * Registers a candidate with the publisher named [name] for a nav root whose lifecycle is
     * [owner]'s and whose Activity is [host], in a dialog window above [host]'s if
     * [inDialogWindow].
     */
    fun register(
      name: String,
      owner: TestOwner,
      publisher: INavStatePublisher = publisher(name),
      host: Activity? = null,
      inDialogWindow: Boolean = false,
    ): NavLeaseRegistration {
      owners += owner
      val rootInfo =
        NavRootInfo(
          owner.lifecycle,
          activity = host,
          name = name,
          isInDialogWindow = inDialogWindow,
        )
      return checkNotNull(navLeaseCoordinator.register(scopes, rootInfo, publisher))
    }

    /**
     * Registers a candidate for [owner]'s lifecycle, hosted by [host], and applies its first back
     * stack update, which acquires the nav lease if the owner's lifecycle permits it.
     */
    fun acquireLease(
      name: String,
      owner: TestOwner,
      publisher: INavStatePublisher = publisher(name),
      host: Activity? = null,
      inDialogWindow: Boolean = false,
    ): NavLeaseRegistration =
      register(name, owner, publisher, host, inDialogWindow).also { it.onBackStackUpdate() }

    /** Runs [block] while `configureScope` skips its callbacks, e.g., as if the SDK is disabled. */
    fun withoutScope(block: () -> Unit) {
      providesScope = false
      try {
        block()
      } finally {
        providesScope = true
      }
    }

    companion object {
      fun create(): Fixture = Fixture()
    }
  }

  private class FakeNavStatePublisher(
    private val onPublishTo: (IScope) -> Unit,
    private val onRetryTransactionPublication: (IScope) -> Unit,
    private val onUnpublishFrom: (IScope) -> Unit,
    private val onUnregistered: (IScope?) -> Unit,
  ) : INavStatePublisher {
    override fun publishTo(scope: IScope) = onPublishTo(scope)

    override fun retryTransactionPublication(scope: IScope) = onRetryTransactionPublication(scope)

    override fun unpublishFrom(scope: IScope) = onUnpublishFrom(scope)

    override fun onUnregistered(scope: IScope?) = onUnregistered.invoke(scope)
  }
}
