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
import io.sentry.ILogger
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.ISentryClient
import io.sentry.ITransaction
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.ScopeType
import io.sentry.Scopes
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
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
      navLeaseCoordinator.join(
        fixture.scopes,
        NavRootInfo(owner.lifecycle, activity = null),
        ContributorKind.MANUAL,
        fixture.publisher("owner"),
      )

    assertThat(registration).isNull()
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `only one of two registrations for the same lifecycle holds the nav lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val first = fixture.acquireLease("first", owner, kind = ContributorKind.AUTO)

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

    fixture.activityCallbacks.onActivityPostDestroyed(fixture.hostActivity)

    assertThat(fixture.retried).isEmpty()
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

    fixture.withoutScope {
      fixture.activityCallbacks.onActivityPostDestroyed(fixture.coveringActivity)
    }

    assertThat(fixture.retried).isEmpty()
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

  // region contributors of the same nav root

  @Test
  fun `a manual contributor that joins after an auto contributor takes over its nav root`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)

    val manual = fixture.register("manual", owner)

    assertThat(manual.hasLease).isTrue()
    assertThat(manual.isShadowed).isFalse()
    assertThat(auto.hasLease).isFalse()
    assertThat(auto.isShadowed).isTrue()
    assertThat(fixture.demoted).containsExactly("auto")
    assertThat(fixture.published).containsExactly("auto", "manual").inOrder()
  }

  @Test
  fun `an auto contributor that joins after a manual contributor is shadowed`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)

    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)

    assertThat(manual.hasLease).isTrue()
    assertThat(auto.isShadowed).isTrue()
    assertThat(fixture.demoted).isEmpty()
    assertThat(fixture.published).containsExactly("manual")
  }

  @Test
  fun `the first auto contributor of a nav root stays active when another auto contributor joins`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val first = fixture.acquireLease("first", owner, kind = ContributorKind.AUTO)

    val second = fixture.acquireLease("second", owner, kind = ContributorKind.AUTO)

    assertThat(first.hasLease).isTrue()
    assertThat(second.isShadowed).isTrue()
    assertThat(fixture.published).containsExactly("first")
  }

  @Test
  fun `a manual contributor of another nav root doesn't shadow an auto contributor`() {
    val fixture = Fixture.create()
    val auto = fixture.acquireLease("auto", TestOwner(RESUMED), kind = ContributorKind.AUTO)

    val manual = fixture.register("manual", TestOwner(RESUMED))

    assertThat(auto.isShadowed).isFalse()
    assertThat(auto.hasLease).isTrue()
    assertThat(manual.isShadowed).isFalse()
    assertThat(fixture.demoted).isEmpty()
  }

  @Test
  fun `a shadowed contributor's back stack update doesn't take the lease for its nav root`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    val manual = fixture.register("manual", owner)
    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)

    auto.onBackStackUpdate()

    assertThat(manual.hasLease).isFalse()
    assertThat(auto.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
  }

  @Test
  fun `a second contributor joining a resumed root inherits its state without changing resume order or the lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("first", owner)
    val resumedLater = fixture.acquireLease("resumedLater", TestOwner(RESUMED))
    val holder = fixture.acquireLease("holder", TestOwner(RESUMED))

    fixture.acquireLease("second", owner, kind = ContributorKind.AUTO)

    assertThat(owner.lifecycle.observerCount).isEqualTo(1)
    assertThat(holder.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("first", "resumedLater", "holder").inOrder()
    assertThat(fixture.unpublished).containsExactly("first", "resumedLater").inOrder()
    assertThat(fixture.demoted).isEmpty()
    // Falls back to the nav root resumed most recently, which a later join didn't change.
    holder.dispose()
    assertThat(resumedLater.hasLease).isTrue()
  }

  @Test
  fun `a contributor joining with a different host activity keeps the nav root's first one and logs it once`() {
    val fixture = Fixture.create()
    val owner = TestOwner(CREATED)
    fixture.register("first", owner, host = fixture.hostActivity)

    fixture.register("second", owner, host = fixture.coveringActivity)
    fixture.register("third", owner, host = fixture.coveringActivity)

    verify(fixture.logger, times(1))
      .log(
        SentryLevel.DEBUG,
        "A Nav3 effect joined a nav root hosted by %s with a different Activity, %s; ignoring it.",
        fixture.hostActivity.javaClass.name,
        fixture.coveringActivity.javaClass.name,
      )
  }

  @Test
  fun `join() - traces a destroyed lifecycle`() {
    val fixture = Fixture.create()
    val owner = TestOwner(DESTROYED)

    fixture.navLeaseCoordinator.join(
      fixture.scopes,
      NavRootInfo(owner.lifecycle, activity = null, name = "owner"),
      ContributorKind.MANUAL,
      fixture.publisher("owner"),
    )

    assertThat(fixture.trace)
      .containsExactly("nav root owner not registered (its lifecycle is already destroyed)")
  }

  // endregion

  // region leaving a nav root with several contributors

  @Test
  fun `when the active manual contributor leaves, the auto contributor takes over once the reelection runs`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    fixture.published.clear()

    manual.dispose()

    assertThat(fixture.unpublished).containsExactly("manual")
    assertThat(fixture.unregistered).containsExactly("manual" to fixture.scope)
    assertThat(auto.isShadowed).isTrue()
    assertThat(auto.hasLease).isFalse()
    assertThat(fixture.published).isEmpty()
    assertThat(fixture.scheduler.pendingCount).isEqualTo(1)

    fixture.scheduler.runPending()

    assertThat(auto.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("auto")
    verify(fixture.logger)
      .log(
        SentryLevel.DEBUG,
        "Made the %s Nav3 effect the active one of a nav root hosted by %s.",
        ContributorKind.AUTO,
        null,
      )
  }

  @Test
  fun `as active contributors leave, manual contributors take over in join order before auto contributors`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val firstManual = fixture.register("firstManual", owner)
    val secondManual = fixture.register("secondManual", owner)
    val activeAfterJoining = listOf(auto, firstManual, secondManual).filter { !it.isShadowed }

    firstManual.dispose()
    fixture.scheduler.runPending()
    val activeAfterFirstLeaves = listOf(auto, secondManual).filter { !it.isShadowed }
    secondManual.dispose()
    fixture.scheduler.runPending()

    assertThat(activeAfterJoining).containsExactly(firstManual)
    assertThat(activeAfterFirstLeaves).containsExactly(secondManual)
    assertThat(auto.hasLease).isTrue()
    assertThat(fixture.published)
      .containsExactly("auto", "firstManual", "secondManual", "auto")
      .inOrder()
  }

  @Test
  fun `contributors of one nav root share a single lifecycle observer until the last one leaves`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)
    val observersWhileJoined = owner.lifecycle.observerCount

    manual.dispose()
    val observersAfterFirstLeaves = owner.lifecycle.observerCount
    auto.dispose()
    fixture.scheduler.runPending()

    assertThat(observersWhileJoined).isEqualTo(1)
    assertThat(observersAfterFirstLeaves).isEqualTo(1)
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `a posted reelection doesn't publish after another nav root took the lease`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)
    manual.dispose()
    val other = fixture.acquireLease("other", TestOwner(RESUMED))

    fixture.scheduler.runPending()

    assertThat(other.hasLease).isTrue()
    assertThat(auto.isShadowed).isFalse()
    assertThat(auto.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("manual", "other").inOrder()
  }

  @Test
  fun `a posted reelection for a destroyed nav root doesn't disturb the nav root that replaced it`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    fixture.register("auto", owner, kind = ContributorKind.AUTO)
    manual.dispose()
    owner.lifecycle.currentState = DESTROYED
    val replacement = fixture.acquireLease("replacement", TestOwner(RESUMED))

    fixture.scheduler.runPending()

    assertThat(replacement.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("manual", "replacement").inOrder()
    assertThat(fixture.unpublished).containsExactly("manual")
  }

  @Test
  fun `changing the active contributor of a covered nav root doesn't take the lease from the nav root covering it`() {
    val fixture = Fixture.create()
    val coveredOwner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", coveredOwner)
    val auto = fixture.register("auto", coveredOwner, kind = ContributorKind.AUTO)
    coveredOwner.lifecycle.currentState = STARTED
    val covering = fixture.acquireLease("covering", TestOwner(RESUMED))

    manual.dispose()
    fixture.scheduler.runPending()
    val coveringHadLeaseAfterReelection = covering.hasLease
    coveredOwner.lifecycle.currentState = RESUMED

    assertThat(coveringHadLeaseAfterReelection).isTrue()
    assertThat(auto.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("manual", "covering", "auto").inOrder()
  }

  @Test
  fun `a manual contributor joining a covered nav root doesn't take the lease from the nav root covering it`() {
    val fixture = Fixture.create()
    val coveredOwner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", coveredOwner, kind = ContributorKind.AUTO)
    coveredOwner.lifecycle.currentState = STARTED
    val covering = fixture.acquireLease("covering", TestOwner(RESUMED))

    val manual = fixture.acquireLease("manual", coveredOwner)
    val coveringHadLeaseAfterJoin = covering.hasLease
    coveredOwner.lifecycle.currentState = RESUMED

    assertThat(coveringHadLeaseAfterJoin).isTrue()
    assertThat(auto.isShadowed).isTrue()
    assertThat(fixture.demoted).containsExactly("auto")
    assertThat(manual.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("auto", "covering", "manual").inOrder()
  }

  @Test
  fun `a contributor awaits reelection only between the active contributor leaving and the reelection`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    val awaitingWhileManualActive = auto.isAwaitingReelection

    manual.dispose()
    val awaitingAfterManualLeft = auto.isAwaitingReelection
    fixture.scheduler.runPending()

    assertThat(awaitingWhileManualActive).isFalse()
    assertThat(awaitingAfterManualLeft).isTrue()
    assertThat(auto.isAwaitingReelection).isFalse()
  }

  @Test
  fun `a posted reelection tells each remaining contributor whether it was elected`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("first", owner, kind = ContributorKind.AUTO)
    fixture.register("second", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    fixture.elections.clear()

    manual.dispose()
    fixture.scheduler.runPending()

    assertThat(fixture.elections).containsExactly("first" to true, "second" to false)
  }

  @Test
  fun `a contributor joining before a posted reelection runs is elected over the waiting contributors`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    manual.dispose()
    fixture.elections.clear()

    fixture.register("replacement", owner)
    fixture.scheduler.runPending()

    assertThat(fixture.elections).containsExactly("auto" to false, "replacement" to true)
  }

  @Test
  fun `replacing the active contributor while it's still present decides no election`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    fixture.elections.clear()

    fixture.register("manual", owner)

    assertThat(fixture.elections).isEmpty()
  }

  @Test
  fun `a destroyed nav root decides no election for its contributors`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    manual.dispose()
    fixture.elections.clear()

    owner.lifecycle.currentState = DESTROYED
    fixture.scheduler.runPending()

    assertThat(fixture.elections).isEmpty()
  }

  @Test
  fun `disposing a shadowed contributor doesn't touch the published nav state`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    fixture.published.clear()

    auto.dispose()
    fixture.scheduler.runPending()

    assertThat(manual.hasLease).isTrue()
    assertThat(fixture.published).isEmpty()
    assertThat(fixture.unpublished).isEmpty()
    assertThat(fixture.unregistered).containsExactly("auto" to fixture.scope)
  }

  @Test
  fun `several contributors leaving post a single reelection`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val first = fixture.register("first", owner)
    val second = fixture.register("second", owner)

    second.dispose()
    first.dispose()

    assertThat(fixture.scheduler.pendingCount).isEqualTo(1)
    fixture.scheduler.runPending()
    assertThat(auto.hasLease).isTrue()
  }

  @Test
  fun `a contributor joining before a posted reelection runs takes over, and the posted reelection does nothing`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    manual.dispose()
    fixture.published.clear()
    fixture.demoted.clear()

    val replacement = fixture.register("replacement", owner)
    fixture.scheduler.runPending()

    assertThat(replacement.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("replacement")
    assertThat(fixture.demoted).isEmpty()
  }

  @Test
  fun `when the nav root gets the lease while no contributor is active, the posted reelection publishes`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)
    val other = fixture.acquireLease("other", TestOwner(RESUMED))
    manual.dispose()

    other.dispose()

    assertThat(auto.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("manual", "other").inOrder()

    fixture.scheduler.runPending()

    assertThat(auto.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("manual", "other", "auto").inOrder()
  }

  @Test
  fun `contributors leaving together unregister their nav root without promoting one another`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)

    manual.dispose()
    auto.dispose()
    fixture.scheduler.runPending()

    assertThat(fixture.published).containsExactly("manual")
    assertThat(fixture.unregistered)
      .containsExactly("manual" to fixture.scope, "auto" to fixture.scope)
    assertThat(owner.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `destroying a nav root unregisters it and notifies only its active contributor`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    val manual = fixture.acquireLease("manual", owner)
    val auto = fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)

    owner.lifecycle.currentState = DESTROYED
    manual.dispose()
    auto.dispose()
    fixture.scheduler.runPending()

    assertThat(fixture.published).containsExactly("manual")
    assertThat(fixture.unpublished).containsExactly("manual")
    assertThat(fixture.unregistered).containsExactly("manual" to fixture.scope)
    assertThat(auto.hasLease).isFalse()
  }

  @Test
  fun `a contributor joining a lifecycle whose earlier contributors all left registers a fresh nav root`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("first", owner).dispose()

    val second = fixture.acquireLease("second", owner, kind = ContributorKind.AUTO)

    assertThat(second.hasLease).isTrue()
    assertThat(owner.lifecycle.observerCount).isEqualTo(1)
  }

  // endregion

  // region the first back stack update of a nav root with several contributors

  @Test
  fun `when the auto effect leaves before a first update, the promoted manual effect's first update takes the lease from the other root`() {
    val fixture = Fixture.create()
    val other = fixture.acquireLease("other", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val auto = fixture.register("auto", owner, kind = ContributorKind.AUTO)
    val manual = fixture.register("manual", owner)
    auto.onBackStackUpdate()
    auto.dispose()
    fixture.scheduler.runPending()
    check(other.hasLease)

    manual.onBackStackUpdate()

    assertThat(manual.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("other", "manual").inOrder()
  }

  @Test
  fun `when a manual effect joins a root that already handled its first update, it stages without taking the lease until the root resumes`() {
    val fixture = Fixture.create()
    val owner = TestOwner(RESUMED)
    fixture.acquireLease("auto", owner, kind = ContributorKind.AUTO)
    val other = fixture.acquireLease("other", TestOwner(RESUMED))

    val manual = fixture.acquireLease("manual", owner)

    assertThat(other.hasLease).isTrue()
    assertThat(manual.hasLease).isFalse()
    assertThat(fixture.published).containsExactly("auto", "other").inOrder()

    owner.lifecycle.currentState = STARTED
    owner.lifecycle.currentState = RESUMED

    assertThat(manual.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("auto", "other", "manual").inOrder()
  }

  @Test
  fun `a contributor promoted after a back stack update it had while shadowed takes the lease on promotion`() {
    val fixture = Fixture.create()
    val other = fixture.acquireLease("other", TestOwner(RESUMED))
    val owner = TestOwner(RESUMED)
    val first = fixture.register("first", owner, kind = ContributorKind.AUTO)
    val second = fixture.register("second", owner, kind = ContributorKind.AUTO)
    first.dispose()

    second.onBackStackUpdate()

    assertThat(other.hasLease).isTrue()

    fixture.scheduler.runPending()

    assertThat(second.hasLease).isTrue()
    assertThat(fixture.published).containsExactly("other", "second").inOrder()
  }

  // endregion

  // region failures while handing over between contributors

  @Test
  fun `when finishing the demoted contributor's transaction throws on join, the promoted contributor still publishes`() {
    val fixture = Fixture.create()
    val scopes = fixture.realScopes()
    val owner = TestOwner(RESUMED)
    val manualTransaction = mock<ITransaction>()
    val auto =
      fixture.join(
        scopes,
        owner,
        ContributorKind.AUTO,
        fixture.publisher("auto", onDemoteFrom = { throw IllegalStateException("demote failed") }),
      )
    auto.onBackStackUpdate()

    val manual =
      fixture.join(
        scopes,
        owner,
        ContributorKind.MANUAL,
        fixture.publisher("manual", onPublishTo = { it.transaction = manualTransaction }),
      )

    assertThat(manual.hasLease).isTrue()
    assertThat(fixture.scope.transaction).isSameInstanceAs(manualTransaction)
    verify(fixture.logger, times(1))
      .log(eq(SentryLevel.ERROR), any<String>(), any<IllegalStateException>())
  }

  @Test
  fun `when finishing the leaving contributor's transaction throws, the promoted contributor still publishes`() {
    val fixture = Fixture.create()
    val scopes = fixture.realScopes()
    val owner = TestOwner(RESUMED)
    val autoTransaction = mock<ITransaction>()
    val auto =
      fixture.join(
        scopes,
        owner,
        ContributorKind.AUTO,
        fixture.publisher("auto", onPublishTo = { it.transaction = autoTransaction }),
      )
    val manual =
      fixture.join(
        scopes,
        owner,
        ContributorKind.MANUAL,
        fixture.publisher(
          "manual",
          onUnregistered = { throw IllegalStateException("finish failed") },
        ),
      )
    manual.onBackStackUpdate()

    manual.dispose()
    fixture.scheduler.runPending()

    assertThat(auto.hasLease).isTrue()
    assertThat(fixture.scope.transaction).isSameInstanceAs(autoTransaction)
    verify(fixture.logger, times(1))
      .log(eq(SentryLevel.ERROR), any<String>(), any<IllegalStateException>())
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
    val scheduler = QueueingScheduler()

    /** Lines the coordinator traced, in order. */
    val trace = mutableListOf<String>()

    val navLeaseCoordinator =
      NavLeaseCoordinator(tracer = { _, line -> trace += line() }, scheduler = scheduler)

    val logger = mock<ILogger>()

    // Shared by scope and scopes, as in production.
    private val options =
      SentryOptions().apply {
        setLogger(this@Fixture.logger)
        isDebug = true
      }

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

    /** Names of the nav states demoted, in the order they were demoted. */
    val demoted = mutableListOf<String>()

    /** Names of the nav states asked to retry publishing their nav transactions, in order. */
    val retried = mutableListOf<String>()

    /** Names of the nav states told an election was decided, with whether they were elected. */
    val elections = mutableListOf<Pair<String, Boolean>>()

    /** Names of the nav states notified of unregistration, with the scope they were given. */
    val unregistered = mutableListOf<Pair<String, IScope?>>()

    /**
     * `LifecycleRegistry` holds its owner weakly and throws once it's collected, so the fixture
     * keeps registered owners alive for the test.
     */
    private val owners = mutableListOf<LifecycleOwner>()

    /**
     * Publisher named [name] that, by default, records its publication in [published], its
     * transaction publication retries in [retried], its unpublishing in [unpublished], its demotion
     * in [demoted], the elections decided for it in [elections], and its unregistration in
     * [unregistered].
     */
    fun publisher(
      name: String,
      onPublishTo: (IScope) -> Unit = { published += name },
      onRetryTransactionPublication: (IScope) -> Unit = { retried += name },
      onUnpublishFrom: (IScope) -> Unit = { unpublished += name },
      onUnregistered: (IScope?) -> Unit = { unregistered += name to it },
      onDemoteFrom: (IScope) -> Unit = { demoted += name },
      onElectionDecided: (Boolean) -> Unit = { elections += name to it },
    ): INavContributorPublisher =
      FakeNavStatePublisher(
        onPublishTo,
        onRetryTransactionPublication,
        onUnpublishFrom,
        onUnregistered,
        onDemoteFrom,
        onElectionDecided,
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
     * Joins a contributor of [kind] with the publisher named [name] to a nav root whose lifecycle
     * is [owner]'s and whose Activity is [host].
     */
    fun register(
      name: String,
      owner: TestOwner,
      publisher: INavContributorPublisher = publisher(name),
      host: Activity? = null,
      kind: ContributorKind = ContributorKind.MANUAL,
    ): NavLeaseRegistration {
      owners += owner
      val rootInfo = NavRootInfo(owner.lifecycle, activity = host, name = name)
      return checkNotNull(navLeaseCoordinator.join(scopes, rootInfo, kind, publisher))
    }

    /**
     * Joins a contributor of [kind] to [owner]'s lifecycle, hosted by [host], and applies its first
     * back stack update, which acquires the nav lease if the owner's lifecycle permits it.
     */
    fun acquireLease(
      name: String,
      owner: TestOwner,
      publisher: INavContributorPublisher = publisher(name),
      host: Activity? = null,
      kind: ContributorKind = ContributorKind.MANUAL,
    ): NavLeaseRegistration =
      register(name, owner, publisher, host, kind).also { it.onBackStackUpdate() }

    /**
     * Real scopes around [scope], which, unlike [scopes], catch and log a `configureScope`
     * callback's exceptions.
     */
    fun realScopes(): IScopes {
      options.dsn = "http://key@localhost/1"
      options.defaultScopeType = ScopeType.CURRENT
      return Scopes(scope, Scope(options), Scope(options), "nav lease test").also {
        val client = mock<ISentryClient>()
        whenever(client.isEnabled).thenReturn(true)
        it.bindClient(client)
      }
    }

    /** Joins [publisher] as a contributor of [kind] to [owner]'s lifecycle through [scopes]. */
    fun join(
      scopes: IScopes,
      owner: TestOwner,
      kind: ContributorKind,
      publisher: INavContributorPublisher,
    ): NavLeaseRegistration {
      owners += owner
      val rootInfo = NavRootInfo(owner.lifecycle, activity = null)
      return checkNotNull(navLeaseCoordinator.join(scopes, rootInfo, kind, publisher))
    }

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
    private val onDemoteFrom: (IScope) -> Unit,
    private val onElectionDecided: (Boolean) -> Unit,
  ) : INavContributorPublisher {
    override fun publishTo(scope: IScope) = onPublishTo(scope)

    override fun retryTransactionPublication(scope: IScope) = onRetryTransactionPublication(scope)

    override fun unpublishFrom(scope: IScope) = onUnpublishFrom(scope)

    override fun onUnregistered(scope: IScope?) = onUnregistered.invoke(scope)

    override fun demoteFrom(scope: IScope) = onDemoteFrom(scope)

    override fun onElectionDecided(isElected: Boolean) = onElectionDecided.invoke(isElected)
  }

  /** Queues posted reelections until [runPending] runs them, as a main-thread Handler would. */
  private class QueueingScheduler : NavReelectScheduler {
    private val pending = ArrayDeque<Runnable>()

    val pendingCount: Int
      get() = pending.size

    override fun post(action: Runnable) {
      pending.addLast(action)
    }

    fun runPending() {
      while (pending.isNotEmpty()) {
        pending.removeFirst().run()
      }
    }
  }
}
