package io.sentry.compose.navigation3.internal.lifecycle

import android.app.Activity

/**
 * Why a [NavLeaseCoordinator] made a lease decision, as it appears in the decision's trace line.
 *
 * The policy branch that makes a decision picks its reason, so the trace can't explain a decision
 * with a reason the policy didn't use. Each kind of decision has its own closed set of reasons,
 * e.g., a nav root can only decline the lease for a [Decline] reason.
 */
internal sealed interface NavLeaseReason {

  /**
   * This reason as text, for a decision about the nav root named [subject]: the one that takes,
   * loses, keeps, or declines the lease, or that may retry its nav transaction.
   */
  fun describe(subject: String): String

  /** Why the lease moved from one nav root to another. */
  sealed interface Transfer : NavLeaseReason {

    /** The subject is resumed, and the leaseholder it takes the lease from paused or stopped. */
    object Resumed : Transfer {
      override fun describe(subject: String): String = "$subject is resumed"
    }

    /** The leaseholder left, and the subject is the nav root that resumed most recently. */
    object ResumedMostRecently : Transfer {
      override fun describe(subject: String): String =
        "$subject is the nav root that resumed most recently"
    }
  }

  /**
   * Why the leaseholder lost the lease to no other nav root, in a decision that leaves published
   * nav state alone: without a scope there's nothing to unpublish from, and a departing leaseholder
   * unpublishes its own nav state as it leaves.
   */
  sealed interface Release : NavLeaseReason {

    /** Without a scope, no other nav root could publish its nav state, so none takes the lease. */
    object NoScope : Release {
      override fun describe(subject: String): String = "no scope to hand it off"
    }

    /** The leaseholder left, and no other nav root can take the lease. */
    object NoSuccessor : Release {
      override fun describe(subject: String): String = "no other nav root can take it"
    }
  }

  /**
   * Why the leaseholder lost the lease to no other nav root and had its nav state unpublished, as
   * it's no longer what the user is interacting with.
   */
  sealed interface Withdrawal : NavLeaseReason {

    /** The subject paused while its host Activity, [host], stays resumed. */
    class PausedWhileHostResumed(private val host: Activity) : Withdrawal {
      override fun describe(subject: String): String =
        "$subject paused while ${host.debugName} stays resumed"
    }

    /** The subject isn't resumed, and [activity], which has no nav root, covers it. */
    class Covered(private val activity: Activity) : Withdrawal {
      override fun describe(subject: String): String =
        "$subject isn't resumed, and ${activity.debugName} is taken to cover it"
    }
  }

  /** Why the leaseholder keeps the lease after an event that could have moved it. */
  sealed interface Keep : NavLeaseReason {

    /**
     * No other nav root is resumed to take the lease. [pausedHost] is the subject's host Activity
     * if it paused too, to show that the whole Activity is covered rather than only the nav root,
     * or `null`. It's also `null` when the nav root is the Activity itself, whose pause is already
     * the event being traced.
     */
    class NoOtherResumed(private val pausedHost: Activity? = null) : Keep {
      override fun describe(subject: String): String =
        "no other nav root is resumed" +
          pausedHost?.let { ", and ${it.debugName} paused" }.orEmpty()
    }

    /** [activity] hosts a nav root, which takes the lease when it resumes. */
    class ActivityHostsNavRoot(private val activity: Activity) : Keep {
      override fun describe(subject: String): String =
        "${activity.debugName} hosts a nav root, which takes the lease when it resumes"
    }
  }

  /** Why a nav root doesn't take the lease after an event that could have given it the lease. */
  sealed interface Decline : NavLeaseReason {

    /**
     * The subject isn't resumed when it applies its first back stack update, and it has resumed and
     * paused, or [stopped], since it registered, so it isn't what the user is looking at.
     */
    class LeftResumedSinceRegistration(private val stopped: Boolean) : Decline {
      override fun describe(subject: String): String {
        val since = if (stopped) "stopped" else "paused"
        return "it isn't resumed, and it has $since since it registered"
      }
    }

    /** The subject isn't resumed, while the leaseholder, named [holder], is. */
    class BesideResumedLeaseholder(private val holder: String) : Decline {
      override fun describe(subject: String): String =
        "it isn't resumed, while the leaseholder, $holder, is; it takes the lease when it resumes"
    }

    /** The subject isn't resumed, while its host Activity, [host], is. */
    class BesideResumedHost(private val host: Activity) : Decline {
      override fun describe(subject: String): String =
        "it isn't resumed, while ${host.debugName} is; it takes the lease when it resumes"
    }

    /** The subject has no nav state to publish yet. */
    object NoFirstBackStackUpdate : Decline {
      override fun describe(subject: String): String =
        "it hasn't applied its first back stack update"
    }

    /** Without a scope, the subject can't publish. [holder] names the leaseholder, if any. */
    class NoScope(private val holder: String?) : Decline {
      override fun describe(subject: String): String =
        "no scope to publish to" + holder?.let { "; $it keeps the lease" }.orEmpty()
    }
  }

  /** Why the leaseholder doesn't retry a nav transaction when an Activity is destroyed. */
  sealed interface SkipRetry : NavLeaseReason {

    /**
     * The destroyed [activity] hosts the leaseholder, so its `ui.load` transaction can't have
     * blocked the leaseholder's nav transaction.
     */
    class HostDestroyed(private val activity: Activity) : SkipRetry {
      override fun describe(subject: String): String = "${activity.debugName} hosts it"
    }

    /** Without a scope, the leaseholder has nowhere to publish a retried nav transaction. */
    object NoScope : SkipRetry {
      override fun describe(subject: String): String = "no scope"
    }
  }
}
