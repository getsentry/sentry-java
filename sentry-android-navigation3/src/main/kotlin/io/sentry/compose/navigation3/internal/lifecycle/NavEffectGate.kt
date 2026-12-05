package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.ScopesAdapter
import io.sentry.SentryOptions
import io.sentry.util.ExceptionUtils

/**
 * Decides which auto-instrumented `SentryNavEffect`s may observe their back stack, before any of
 * them compete for the nav lease in [NavLeaseCoordinator].
 *
 * `NavLeaseCoordinator` arbitrates between nav roots (Activities and Fragments) as they come and
 * go. It assumes each nav root has at most one effect. Auto-instrumentation breaks that assumption:
 * it gives every `NavDisplay(backStack = ...)` an effect, including nested `NavDisplay`s and ones
 * whose app also calls `SentryNavEffect` itself. This gate keeps the auto-instrumented effects in a
 * nav root from recording alongside each other or alongside the app's own effects, so the
 * coordinator keeps receiving the setups it was designed for.
 *
 * The gate groups effects by nav root. Within a nav root:
 * - Manual effects always record. They only register their presence, with [registerManual].
 * - While any manual effect is present, every auto-instrumented effect is dormant.
 * - Otherwise, the first auto-instrumented effect registered with [registerAuto] is active, and the
 *   others are dormant.
 * - An auto-instrumented effect whose `NavDisplay` is nested in an entry of another
 *   auto-instrumented `NavDisplay` registers with [registerNested] and is ignored: it's never
 *   active, and it isn't counted among the auto-instrumented effects above.
 *
 * An active auto-instrumented effect may observe its back stack, and a dormant one may not. Effects
 * in different nav roots don't affect each other.
 *
 * Whenever an effect registers or leaves, the gate applies this rule at once. It deactivates the
 * auto-instrumented effects that lost first, then activates the new winners in registration order,
 * so a dormant effect takes over as soon as the effect ahead of it leaves. Applying the rule at
 * once lets an effect start recording before the destination's own effects run in the same frame,
 * so they see its nav transaction.
 *
 * **How the lease sees the gate's decisions**
 *
 * The gate never decides which nav root holds the nav lease. It decides which effects are
 * registered with [NavLeaseCoordinator]: an auto-instrumented effect registers when the gate
 * activates it and unregisters when the gate deactivates it, and a manual effect registers on its
 * own. The coordinator can't tell one effect of a nav root from another, so whenever the gate
 * switches which effect records for a nav root, the coordinator sees that nav root leave and a new
 * one arrive, and applies its lease policy to them as such. To predict what a switch does to the
 * lease, apply the policy to "a nav root left, and a new one arrived". See this package's README,
 * which lists each switch and its consequences, e.g., that the new arrival can take the lease from
 * another resumed nav root.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Confine its use to the main thread, where compositions apply
 * their effects.
 */
internal class NavEffectGate(
  /** Records each effect that registers or leaves, and the gate's decisions about it. */
  private val tracer: NavLeaseTracer = LoggerNavLeaseTracer,
  /** The options whose logger [tracer] uses. */
  private val options: () -> SentryOptions = { ScopesAdapter.getInstance().options },
) {

  /** Registered effects, in registration order. */
  private val members = mutableListOf<Member>()

  /** How many auto-instrumented effects have registered in each nav root, to number them. */
  private val autoEffectsByRootName = mutableMapOf<String, Int>()

  /**
   * Registers the presence of a manual effect in [root], which keeps every auto-instrumented effect
   * in [root] dormant until the returned registration is disposed. The manual effect itself is
   * never deactivated.
   *
   * The manual effect must register before the auto-instrumented effect in its nav root. A manual
   * effect called before its `NavDisplay`, in the same composition or an enclosing one, does. If it
   * registers later, its first screen is recorded twice:
   * 1. The auto-instrumented effect activates and starts a transaction for the first screen.
   * 2. The manual effect registers, and the auto-instrumented effect goes dormant, which finishes
   *    that transaction.
   * 3. The manual effect starts a second transaction for the same screen.
   *
   * The result is two transactions and two breadcrumbs for one screen.
   *
   * [root] is the View tree's `LifecycleOwner`, compared by identity.
   */
  fun registerManual(root: Any, rootName: String = root.debugName): NavEffectGateRegistration {
    val member = Member(root, listener = null, label = "$rootName's manual effect")
    members += member
    // A manual effect only affects auto-instrumented effects in its nav root, so it's traced only
    // beside one.
    if (hasAutoEffectIn(root)) {
      trace { "${member.label} registered with the gate" }
    }
    update()
    return member
  }

  /** Whether an auto-instrumented effect in [root] is registered. */
  private fun hasAutoEffectIn(root: Any): Boolean = members.any { it.isAuto && it.root === root }

  /**
   * Registers an auto-instrumented effect in [root], and activates or deactivates registered
   * auto-instrumented effects as the gate's rule requires. [listener] is told when the effect
   * becomes active or dormant, possibly before this method returns.
   *
   * The first auto-instrumented effect registered in a nav root wins. A `NavDisplay` nested in
   * another's entry registers with [registerNested] instead, so this order only decides between
   * `NavDisplay`s that aren't nested in one another, e.g., siblings. Recording the innermost or
   * most recent `NavDisplay` instead would need a two-level nav lease that can switch effects
   * without finishing their transactions, not a change to this ordering.
   *
   * [root] is the View tree's `LifecycleOwner`, compared by identity.
   */
  fun registerAuto(
    root: Any,
    listener: NavEffectGateListener,
    rootName: String = root.debugName,
  ): NavEffectGateRegistration {
    val number = (autoEffectsByRootName[rootName] ?: 0) + 1
    autoEffectsByRootName[rootName] = number
    val member = Member(root, listener, label = "$rootName's auto-instrumented effect #$number")
    members += member
    trace { "${member.label} registered with the gate" }
    update()
    if (!member.isActive) {
      trace {
        "  gate keeps ${member.label} dormant (${dormancyReason(member)}), so the lease doesn't " +
          "see it"
      }
    }
    return member
  }

  /**
   * Registers an auto-instrumented effect in [root] whose `NavDisplay` is nested in an entry of
   * another auto-instrumented `NavDisplay`, and ignores it: it's never activated, and it doesn't
   * count as an auto-instrumented effect of [root]. Registering only traces it.
   *
   * The outer `NavDisplay`'s effect records for [root], or the manual effect that outranks it, so
   * the nested one would only ever be dormant. Unlike a dormant effect, an ignored one can't be
   * activated when the effect ahead of it leaves. That matters when both leave the composition in
   * one frame: Compose may dispose the outer one's effect first (it does on API 28 and 37 devices),
   * and activating the nested one in between would record a visit to a `NavDisplay` that's leaving.
   *
   * [root] is the View tree's `LifecycleOwner`, compared by identity.
   */
  fun registerNested(root: Any, rootName: String = root.debugName): NavEffectGateRegistration {
    val number = (autoEffectsByRootName[rootName] ?: 0) + 1
    autoEffectsByRootName[rootName] = number
    val label = "$rootName's auto-instrumented effect #$number"
    trace { "$label registered with the gate" }
    trace {
      "  gate ignores $label (an ancestor NavDisplay is auto-instrumented), so the lease " +
        "doesn't see it"
    }
    return IgnoredMember(label)
  }

  /** Why [member], an auto-instrumented effect, isn't one of the [winners], for traces. */
  private fun dormancyReason(member: Member): String {
    if (members.any { it.isManual && it.root === member.root }) {
      return "a manual effect is present in its nav root"
    }
    val first = members.first { it.isAuto && it.root === member.root }
    return "${first.label} registered first"
  }

  private fun update() {
    val winners = winners()
    for (member in members.toList()) {
      val listener = member.listener ?: continue
      if (member.isActive && member !in winners) {
        member.isActive = false
        trace {
          "  gate deactivates ${member.label} (${dormancyReason(member)}), which unregisters it " +
            "from the lease"
        }
        listener.onDeactivated()
      }
    }
    for (member in members.toList()) {
      val listener = member.listener ?: continue
      if (!member.isActive && member in winners && member in members) {
        member.isActive = true
        trace {
          "  gate activates ${member.label} (no manual effect or earlier auto-instrumented effect " +
            "is in its nav root), which registers it with the lease as a new nav root"
        }
        listener.onActivated()
      }
    }
  }

  private fun winners(): Set<Member> =
    members
      .filter { member ->
        member.isAuto &&
          members.none { it.isManual && it.root === member.root } &&
          members.first { it.isAuto && it.root === member.root } === member
      }
      .toSet()

  /**
   * Traces the line [line] builds. Ignores what tracing throws, as the trace calls the host app's
   * logger, and the gate's decisions must still complete.
   */
  @Suppress("TooGenericExceptionCaught")
  private fun trace(line: () -> String) {
    try {
      tracer.trace(options(), line)
    } catch (t: Throwable) {
      ExceptionUtils.rethrowIfFatal(t)
    }
  }

  /** An ignored effect, which [registerNested] registered. */
  private inner class IgnoredMember(
    /** This effect's name in traces. */
    private val label: String,
  ) : NavEffectGateRegistration {

    private var isDisposed = false

    override fun dispose() {
      if (isDisposed) {
        return
      }
      isDisposed = true
      trace { "$label left the gate (it was ignored)" }
    }
  }

  /** A registered effect. Manual effects have no [listener], since they're never deactivated. */
  private inner class Member(
    val root: Any,
    val listener: NavEffectGateListener?,
    /** This effect's name in traces. */
    val label: String,
  ) : NavEffectGateRegistration {

    val isManual: Boolean
      get() = listener == null

    val isAuto: Boolean
      get() = listener != null

    var isActive: Boolean = false

    override fun dispose() {
      if (!members.remove(this)) {
        return
      }
      if (isAuto || hasAutoEffectIn(root)) {
        trace {
          "$label left the gate" +
            when {
              // Its nav root may already have unregistered, e.g., on ON_DESTROY, so this doesn't
              // claim it unregisters now.
              isAuto && isActive -> " (it was active)"
              isAuto -> " (it was dormant)"
              else -> ""
            }
        }
      }
      if (isAuto && isActive) {
        isActive = false
        listener?.onDeactivated()
      }
      update()
    }
  }
}

/** Receives a [NavEffectGate]'s decisions about one auto-instrumented effect. */
internal interface NavEffectGateListener {

  /** The effect may now observe its back stack. */
  fun onActivated()

  /** The effect must stop observing its back stack and release anything it published. */
  fun onDeactivated()
}

/** An effect's registration with a [NavEffectGate], until it's [disposed][dispose]. */
internal interface NavEffectGateRegistration {

  /**
   * Unregisters the effect, deactivating it first if it's an active auto-instrumented effect, and
   * lets the next eligible auto-instrumented effect take over. Does nothing once disposed.
   */
  fun dispose()
}

/**
 * The [NavEffectGate] shared by every `SentryNavEffect` and auto-instrumented `NavDisplay` in the
 * process, so manual effects can keep auto-instrumented ones in the same nav root dormant.
 */
internal val defaultNavEffectGate: NavEffectGate = NavEffectGate()
