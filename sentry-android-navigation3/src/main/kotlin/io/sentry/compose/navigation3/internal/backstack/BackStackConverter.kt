package io.sentry.compose.navigation3.internal.backstack

import androidx.compose.runtime.snapshots.Snapshot
import io.sentry.ILogger
import io.sentry.SentryLevel.WARNING
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentSource
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.HostArgumentSource
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.common.UnknownEntryReasonReporter
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason.Companion.ARGUMENT_DROP_REASON_KEY
import io.sentry.compose.navigation3.internal.contract.BACK_STACK_ENTRY_ARGUMENTS_KEY
import io.sentry.compose.navigation3.internal.contract.BACK_STACK_ENTRY_KEY
import io.sentry.compose.navigation3.internal.contract.TRANSACTION_ARGUMENTS_KEY
import io.sentry.compose.navigation3.internal.contract.UNKNOWN_ENTRY_NAME
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason.Companion.UNKNOWN_ENTRY_REASON_KEY
import io.sentry.util.ExceptionUtils

/**
 * Converts the host app back stack into a list of [NormalizedSentryBackStackEntry]s.
 *
 * **Exception handling**
 *
 * Invocations of the host-provided [BackStackEntryMapper] and sanitization of host-defined
 * arguments are protected by broad `try-catch` clauses, as each may throw arbitrary exceptions.
 *
 * We avoid failing fast on the assumption that nav telemetry is supplemental, and falling back to
 * an [UNKNOWN_ENTRY_NAME] or losing an argument map is preferable to crashing.
 *
 * **Threading policy**
 *
 * This class performs work synchronously on the calling thread. The host app's
 * `BackStackEntryMapper` is invoked on that same thread and should remain small, non-blocking, and
 * safe for the caller's threading context.
 */
internal class BackStackConverter<T : Any>(
  private val entryMapper: ForwardingBackStackEntryMapper<T>,
  private val logger: ILogger,
) {

  /**
   * Converts the provided [backStack] into a list of [NormalizedSentryBackStackEntry]s by invoking
   * the host app-provided [entryMapper] and normalizing the results.
   *
   * The returned list has the same order as `backStack`.
   */
  fun convert(
    backStack: List<T>,
    retentionPolicy: RetentionPolicy,
  ): List<NormalizedSentryBackStackEntry> {
    val warningState = WarningState()
    val sanitizer = ArgumentSanitizer(logger, warningState)

    val entries = MutableList<NormalizedSentryBackStackEntry?>(backStack.size) { null }
    val indicesInPolicyOrder =
      when (retentionPolicy) {
        RetentionPolicy.KEEP_FIRST -> backStack.indices
        RetentionPolicy.KEEP_LAST -> backStack.indices.reversed()
      }

    for (index in indicesInPolicyOrder) {
      val entry = backStack[index]
      entries[index] = normalize(entry, sanitizer, warningState)
    }

    return entries.requireNoNulls()
  }

  @Suppress("TooGenericExceptionCaught")
  private fun normalize(
    backStackEntry: T,
    sanitizer: ArgumentSanitizer,
    warningState: WarningState,
  ): NormalizedSentryBackStackEntry {
    val (info, reportedReason) =
      try {
        UnknownEntryReasonReporter.collect { entryMapper.map(backStackEntry) }
      } catch (t: Throwable) {
        // Back stack entry mappers are host app callbacks.
        ExceptionUtils.rethrowIfFatal(t)
        warningState.logMapperFailureWarning(logger, t)
        return NormalizedSentryBackStackEntry(
          name = UNKNOWN_ENTRY_NAME,
          unknownEntryReason = UnknownEntryReason.MAPPING_FAILED,
        )
      }

    if (info == null) {
      return NormalizedSentryBackStackEntry(
        name = UNKNOWN_ENTRY_NAME,
        unknownEntryReason = reportedReason ?: UnknownEntryReason.UNMAPPED,
      )
    }

    val sanitizedArguments =
      info.arguments?.let { arguments ->
        // Argument conversion may read Compose state through host app code. Suppress read
        // observation so changes to that state don't trigger recomposition solely b/c our
        // telemetry code read it.
        Snapshot.withoutReadObservation { sanitizer.sanitizeEntry(arguments) }
      } ?: SanitizedArguments(emptyMap())
    val formattedName = NormalizedSentryBackStackEntry.formatName(info.name)

    return if (formattedName.isBlank()) {
      warningState.logInvalidNameWarning(logger)
      NormalizedSentryBackStackEntry(
        name = UNKNOWN_ENTRY_NAME,
        arguments = sanitizedArguments.values,
        argumentDropReason = sanitizedArguments.dropReason,
        unknownEntryReason = UnknownEntryReason.BLANK_NAME,
      )
    } else {
      NormalizedSentryBackStackEntry(
        name = formattedName,
        arguments = sanitizedArguments.values,
        argumentDropReason = sanitizedArguments.dropReason,
      )
    }
  }

  /**
   * Specifies whether entry info starting at the initial or final element of a back stack list
   * should be preserved if a size budget is exceeded.
   *
   * Most clients will want to select the policy that starts at the top of their back stack.
   */
  internal enum class RetentionPolicy {

    /**
     * Retains entry info for lower indexed elements in the back stack list if a particular info
     * budget is reached. Retention starts at index 0 and increments until the budget is exhausted.
     */
    KEEP_FIRST,

    /**
     * Retains entry info for higher indexed elements in the back stack list if a particular info
     * budget is reached. Retention starts at lastIndex and decrements until the budget is
     * exhausted.
     */
    KEEP_LAST,
  }

  internal data class SanitizedArguments(
    val values: Map<String, Any?>,
    val dropReason: ArgumentDropReason? = null,
  )

  /**
   * Sanitizes the arguments the [entryMapper] returns for back stack entries and returns them in a
   * [serializable form][SanitizedArguments.values].
   *
   * Each entry's arguments are written into a [TreeArgumentSink], which bounds depth and total
   * value count, and rejects cyclic structures. Arguments that are an [ArgumentSource] write
   * themselves (e.g., those of `SerialNameAndProperties`); any other map is written by a
   * [HostArgumentSource].
   *
   * One instance is shared across every entry in a single [convert] call, so the value and
   * character budgets span the whole update.
   */
  internal class ArgumentSanitizer(
    private val logger: ILogger,
    private val warningState: WarningState,
  ) {

    private val budget = ArgumentBudget()
    private var dropReason: ArgumentDropReason? = null

    /**
     * Sanitizes one entry's raw argument inputs and returns the result.
     *
     * [SanitizedArguments.values] will be empty if [raw] is empty or if the arguments were dropped.
     * Arguments can be dropped if:
     *
     * - a previously processed entry exceeded the shared value or character budget;
     * - an argument constraint is violated; or
     * - conversion fails.
     *
     * [SanitizedArguments.dropReason] will be non-null if and only if arguments are dropped.
     */
    @Suppress("TooGenericExceptionCaught")
    fun sanitizeEntry(raw: Map<String, Any?>): SanitizedArguments {
      dropReason?.let { reason ->
        return SanitizedArguments(emptyMap(), reason)
      }

      val source =
        raw as? ArgumentSource
          ?: HostArgumentSource(raw) { warningState.logUnsupportedValueWarning(it, logger) }
      val sink = TreeArgumentSink(budget)

      // A constraint violation the sink recorded takes precedence over whatever the source threw,
      // as the source may have caught it and thrown something else, and it decides whether older
      // entries keep their arguments.
      return try {
        source.writeTo(sink)
        // Record only the copy the sink built. A mapper's arguments may keep their back stack entry
        // in memory (e.g., KotlinxArgumentSource, which encodes lazily).
        SanitizedArguments(sink.argumentsOrThrow())
      } catch (drop: DropArgumentsException) {
        drop(sink.failure ?: drop)
      } catch (t: Throwable) {
        // Extracted maps may invoke host app code while iterating or stringifying values.
        ExceptionUtils.rethrowIfFatal(t)
        sink.failure?.let {
          return drop(it)
        }
        logger.log(WARNING, DropArgumentsException.STRUCTURE_WARNING, t)
        SanitizedArguments(emptyMap(), ArgumentDropReason.SANITIZATION_FAILED)
      }
    }

    private fun drop(drop: DropArgumentsException): SanitizedArguments {
      if (drop.reason.exhaustsUpdateBudget) {
        dropReason = drop.reason
      }
      drop.warning?.let { logger.log(WARNING, it) }
      return SanitizedArguments(emptyMap(), drop.reason)
    }
  }

  /** A small state wrapper that lets us avoid spamming logs when sanitizing arguments. */
  internal class WarningState {

    private var hasLoggedInvalidNameWarning = false
    private var hasLoggedMapperFailureWarning = false
    private var hasLoggedUnsupportedValueWarning = false

    fun logInvalidNameWarning(logger: ILogger) {
      if (hasLoggedInvalidNameWarning) {
        return
      }

      logger.log(
        WARNING,
        "Nav3 backStackEntryMapper returned a blank name. Using $UNKNOWN_ENTRY_NAME.",
      )
      hasLoggedInvalidNameWarning = true
    }

    fun logMapperFailureWarning(logger: ILogger, throwable: Throwable) {
      if (hasLoggedMapperFailureWarning) {
        return
      }

      logger.log(
        WARNING,
        "Nav3 backStackEntryMapper threw. Using $UNKNOWN_ENTRY_NAME without arguments.",
        throwable,
      )
      hasLoggedMapperFailureWarning = true
    }

    fun logUnsupportedValueWarning(typeName: String?, logger: ILogger) {
      if (hasLoggedUnsupportedValueWarning) {
        return
      }

      logger.log(
        WARNING,
        "Nav3 argument type %s is unsupported. Using toString(). Return scalars, enums, maps, " +
          "collections, or arrays from BackStackEntryMapper.",
        typeName,
      )
      hasLoggedUnsupportedValueWarning = true
    }
  }
}

/** A normalized version of a [SentryBackStackEntry] produced by a [BackStackEntryMapper]. */
internal data class NormalizedSentryBackStackEntry(
  /** A [SentryBackStackEntry.name] trimmed and formatted to include a leading "/". */
  val name: String,
  /** Sanitized [SentryBackStackEntry.arguments] (i.e., bounded in size and depth). */
  val arguments: Map<String, Any?> = emptyMap(),
  /** The reason why the SDK dropped the entry's arguments, or null if no arguments were dropped. */
  val argumentDropReason: ArgumentDropReason? = null,
  /** Why the entry was recorded as [UNKNOWN_ENTRY_NAME], or `null` if it has a name. */
  val unknownEntryReason: UnknownEntryReason? = null,
) {

  companion object {

    /**
     * Trims [name] and adds a "/" prefix if one isn't already present.
     *
     * Matches the Nav2, Dart, and Web naming patterns.
     */
    fun formatName(name: String): String {
      val trimmedName = name.trim()
      return when {
        trimmedName.isEmpty() -> ""
        trimmedName.startsWith("/") -> trimmedName
        else -> "/$trimmedName"
      }
    }
  }

  /** Returns sanitized host arguments together with SDK-owned argument metadata. */
  fun argumentsWithMetadata(): Map<String, Any?> {
    val reason = argumentDropReason ?: return arguments
    return buildMap {
      putAll(arguments)
      put(ARGUMENT_DROP_REASON_KEY, reason.serializedValue)
    }
  }

  /**
   * Returns this entry in serialized form. E.g.:
   * ```
   *  {
   *    "entry": "/ProductScreen"
   *    "entry_arguments": {
   *      "product_id": 12345
   *      "promo_id:": "spring-marketing-drive-2026"
   *    }
   *  }
   * ```
   *
   * An unnamed entry also has its [unknownEntryReason], e.g.:
   * ```
   *  {
   *    "entry": "/unknown"
   *    "unknown_entry_reason": "entry_not_annotated"
   *  }
   * ```
   */
  fun serialize(): Map<String, Any?> = buildMap {
    put(BACK_STACK_ENTRY_KEY, name)
    unknownEntryReason?.let { put(UNKNOWN_ENTRY_REASON_KEY, it.serializedValue) }
    argumentsWithMetadata()
      .takeIf { it.isNotEmpty() }
      ?.let { put(BACK_STACK_ENTRY_ARGUMENTS_KEY, it) }
  }
}

/** Returns the data to set on the nav transaction of a destination this entry is the top of. */
internal fun NormalizedSentryBackStackEntry.transactionData(): Map<String, Any> = buildMap {
  argumentsWithMetadata().takeIf { it.isNotEmpty() }?.let { put(TRANSACTION_ARGUMENTS_KEY, it) }
  unknownEntryReason?.let { put(UNKNOWN_ENTRY_REASON_KEY, it.serializedValue) }
}

internal fun List<NormalizedSentryBackStackEntry>.serialize(): List<Map<String, Any?>> =
  map(NormalizedSentryBackStackEntry::serialize)
