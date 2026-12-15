package io.sentry.compose.navigation3.internal.common

import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_VALUES
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason

/**
 * The core protocol for the subsystem that converts properties of back stack entries into Sentry
 * arguments.
 *
 * An [ArgumentSource] pushes information about one back stack entry's properties into an
 * [ArgumentSink] as the source produces them. Sink implementations are expected to materialize the
 * provided info into a tree of arguments, where the tree has a bounded size and height.
 *
 * Sinks must throw a [DropArgumentsException] if a write violates a constraint or [reject] is
 * called. Every write thereafter will throw the same exception. [TreeArgumentSink.write] runs a
 * source and returns an [ArgumentWriteResult], so that callers needn't work out which failure
 * decides the outcome.
 *
 * **The argument conversion subsystem**
 *
 * With Nav3, host apps manage their own nav back stack, which they implement as a list of
 * arbitrarily typed entries. In order to be displayed in Sentry, each of those entries has to be
 * mapped to a Sentry name (e.g., ProductDetailScreen) and zero or more arguments (e.g.,
 * productId="123abc"). There are two ways for host apps to provide us with those mappings:
 *
 * 1. via a custom `BackStackEntryMapper`; or
 *
 * 2. via one of our own built-in mappers (viz., `BackStackEntryMapper.SerialName` or
 *    `BackStackEntryMapper.SerialNameAndProperties`).
 *
 * `ArgumentSink` and `ArgumentSource` create the seam that lets us support differentiated
 * processing on the source side (the host app's logic vs built-in logic) but uniform processing on
 * the sink side (argument pruning, protecting against constraint violation, and tree
 * materialization).
 *
 * Here are the moving parts:
 * ```text
 *      Custom mapper       SerialNameAndProperties
 *            │          ┌───────────────────────────┐
 *            │          │     KotlinxArguments      │
 *            │          │  (drives encoder, writes  │
 *            │          │      to its own sink)     │
 *            │          └─────────────┬─────────────┘
 *            │ plain map              │ plain map
 *            └──────────────┬─────────┘
 *                           ▼
 *                ┌─────────────────────┐
 *                │ HostArgumentSource  │
 *                │ (any mapper's map)  │
 *                └──────────┬──────────┘
 *                           ▼
 *           ┌───────────────────────────────┐
 *           │         ArgumentSink          │
 *           └───────────────────────────────┘
 *                           ▲  implements
 *           ┌───────────────┴───────────────┐
 *           │       TreeArgumentSink        │
 *           │                               │           ┌────────────────────────┐
 *           │   Enforce + materialize:      │ spends ──▶│     ArgumentBudget     │
 *           │   • builds the argument tree  │           └────────────────────────┘
 *           │   • prevents constraint       │           ┌────────────────────────┐
 *           │      violation (e.g., depth)  │ throws ──▶│ DropArgumentsException │
 *           └───────────────────────────────┘           └────────────────────────┘
 * ```
 *
 * Note: we walk arguments twice for SerialNameAndProperties. Doing so greatly simplifies our code
 * by allowing `ArgumentSanitizer` to treat every mapper's arguments identically. The cost is
 * bounded by the argument limits and the cap on captured back stack entries.
 */
internal interface ArgumentSink {

  /**
   * Throws the first [DropArgumentsException] that a write or [reject] threw, if any, even if a
   * source caught it. Lets a source stop before running more host app code for an entry whose
   * arguments will be dropped.
   */
  fun checkNotDropped()

  /** Starts a map as the next value. Call [end] when finished. */
  fun beginMap()

  /** Starts a list as the next value. Call [end] when finished. */
  fun beginList()

  /**
   * Names the next value in the current map.
   *
   * Throws [DropArgumentsException] if the map already has a value named [name], as recording only
   * one of them would show Sentry a partial map as if it were complete. [describeDuplicate] returns
   * the warning to log in that case.
   */
  fun key(
    name: String,
    describeDuplicate: () -> String = { DropArgumentsException.DUPLICATE_KEY_WARNING },
  )

  /**
   * Writes [value] as the next value. Supports `null`, [Boolean], [Number], [CharSequence], and
   * [Char]; text is recorded as a [String].
   */
  fun scalar(value: Any?)

  /**
   * Writes the value [compute] returns as the next value, as for [scalar]. A sink that enforces
   * limits checks that the value can be written before calling [compute], so that host app code
   * (e.g., a `toString()`) doesn't run for a value that won't be recorded, and can't replace the
   * limit's drop reason with its own failure.
   */
  fun computedScalar(compute: () -> Any?) {
    scalar(compute())
  }

  /** Ends the most recently started map or list. */
  fun end()

  /**
   * Reports the violation of a constraint that a source enforces itself, rather than one broken via
   * a write (e.g., a host app's map that contains itself, or how deeply serializers nest). Throws
   * the resulting [DropArgumentsException].
   *
   * If a constraint was already violated, throws its `DropArgumentsException` instead.
   */
  fun reject(reason: ArgumentDropReason, warning: String): Nothing

  /**
   * Throws [ArgumentProtocolException] if a map or list is still open or a key has no value, so
   * that a source that stops part-way doesn't record a partial tree as complete. Call after the
   * last write.
   */
  fun checkComplete()
}

/**
 * Something that knows how to write a back stack entry's properties or arguments to an
 * [ArgumentSink].
 *
 * Sources have the following responsibilities:
 *
 * - choose which data to expose to the sink; and
 *
 * - enforce constraints the sink can't address because they aren't reflected in the sink's
 *   materialized tree (e.g., prohibit cycles in a custom mapper's arguments).
 *
 * Sources may implement additional functionality as needed, e.g., the source backing
 * `SerialNameAndProperties` filters sensitive values to comply with Sentry's
 * [sensitive denylist policy](https://develop.sentry.dev/sdk/foundations/client/data-collection/#sensitive-denylist).
 */
internal fun interface ArgumentSource {
  fun writeTo(sink: ArgumentSink)
}

/** The outcome of writing one back stack entry's arguments with [TreeArgumentSink.write]. */
internal sealed interface ArgumentWriteResult {

  /** The source wrote [arguments] without violating a constraint. */
  class Written(val arguments: Map<String, Any?>) : ArgumentWriteResult

  /**
   * A constraint was violated, so the entry's arguments are dropped for [drop]'s reason. This is
   * the first violation, even if the source caught it and threw something else.
   */
  class Dropped(val drop: DropArgumentsException) : ArgumentWriteResult

  /** The source threw [cause] without violating a constraint, e.g., a host app `toString()`. */
  class Failed(val cause: Throwable) : ArgumentWriteResult
}

/**
 * The value and character budgets shared by the entries of one back stack update.
 *
 * Throws a [DropArgumentsException] if the remaining budget is insufficient.
 */
internal class ArgumentBudget {

  private var remainingValues = MAX_ARGUMENT_VALUES
  private var remainingCharacters = MAX_ARGUMENT_CHARACTERS

  /** Spends one value. */
  fun spendValue() {
    if (--remainingValues < 0) {
      throw DropArgumentsException(
        ArgumentDropReason.MAX_COUNT,
        DropArgumentsException.MAX_COUNT_WARNING,
      )
    }
  }

  /**
   * Returns [text] as a [String] after spending its characters.
   *
   * Checks [text]'s length before converting it, so that host app text that doesn't fit isn't
   * copied, and again after, in case a custom [CharSequence]'s length doesn't match its text.
   */
  fun spendText(text: CharSequence): String {
    checkFits(text.length)
    val string = text.toString()
    checkFits(string.length)
    remainingCharacters -= string.length
    return string
  }

  private fun checkFits(characters: Int) {
    if (characters > remainingCharacters) {
      throw DropArgumentsException(
        ArgumentDropReason.CHARACTER_LIMIT,
        DropArgumentsException.MAX_CHARACTER_WARNING,
      )
    }
  }
}

/**
 * Thrown when an [ArgumentSink] is written to out of order or with a value it can't record, e.g., a
 * map value without a key.
 *
 * Signals either a bug in the SDK or a custom serializer that writes values outside its elements,
 * as opposed to a serializer that threw an exception of its own.
 */
internal class ArgumentProtocolException(message: String) : IllegalStateException(message)

/**
 * Control-flow signal to drop a back stack entry's arguments, logging [warning]. Overrides
 * [fillInStackTrace] to skip stack-trace capture.
 */
internal class DropArgumentsException(val reason: ArgumentDropReason, val warning: String) :
  RuntimeException() {

  override fun fillInStackTrace(): Throwable = this

  companion object {

    const val DUPLICATE_KEY_WARNING =
      "Nav3 map keys stringify to the same string. Dropping this entry's arguments."

    const val MAX_CHARACTER_WARNING =
      "Nav3 back stack update exceeded the argument character limit. Dropping arguments for " +
        "this and older entries."

    const val MAX_COUNT_WARNING =
      "Nav3 back stack update exceeded the argument value limit. Dropping arguments for this " +
        "and older entries."

    const val STRUCTURE_WARNING =
      "Nav3 argument sanitization failed (possibly cyclic or too deeply nested). Dropping this " +
        "entry's arguments."
  }
}
