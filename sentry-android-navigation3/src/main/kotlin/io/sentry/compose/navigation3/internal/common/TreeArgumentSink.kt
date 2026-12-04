package io.sentry.compose.navigation3.internal.common

import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_DEPTH
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.util.ExceptionUtils

/**
 * An [ArgumentSink] that materializes an argument tree for a single back stack entry and enforces
 * argument constraints.
 *
 * **Argument constraints**
 *
 * Rejects excessive nesting, duplicate keys, and writes that exceed the value or character limits
 * in [budget].
 *
 * Once a constraint is violated or [reject] is called, a [DropArgumentsException] is thrown. Both
 * subsequent writes and [argumentsOrThrow] rethrow the same failure to prevent an [ArgumentSource]
 * from accidentally generating partial arguments.
 *
 * Use [write] to run a source and get its outcome.
 */
@Suppress("TooManyFunctions")
internal class TreeArgumentSink(
  /** The argument budget shared across all back stack entries processed in one update. */
  private val budget: ArgumentBudget,
) : ArgumentSink {

  private val root = LinkedHashMap<String, Any?>()

  /** The open containers, innermost last. */
  private val containers = ArrayList<Any>().apply { add(root) }

  private var pendingKey: String? = null

  /** The first [DropArgumentsException] a write or [reject] threw, or `null` if none has. */
  private var failure: DropArgumentsException? = null

  /**
   * Has [source] write the entry's arguments to this sink and returns the outcome.
   *
   * A constraint violation this sink recorded decides the outcome over whatever [source] threw or
   * returned, since a source that runs host app code may catch the violation and throw something
   * else, or return normally.
   */
  fun write(source: ArgumentSource): ArgumentWriteResult =
    try {
      source.writeTo(this)
      ArgumentWriteResult.Written(argumentsOrThrow())
    } catch (drop: DropArgumentsException) {
      ArgumentWriteResult.Dropped(failure ?: drop)
    } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
      // Broad because sources run host app code (e.g., serializers, toString()), which can throw
      // anything. The entry's arguments are dropped; the caller logs the cause.
      ExceptionUtils.rethrowIfFatal(t)
      failure?.let { ArgumentWriteResult.Dropped(it) } ?: ArgumentWriteResult.Failed(t)
    }

  override fun checkNotDropped() {
    failure?.let { throw it }
  }

  override fun beginMap() = guarded { begin(LinkedHashMap<String, Any?>()) }

  override fun beginList() = guarded { begin(ArrayList<Any?>()) }

  override fun key(name: String, describeDuplicate: () -> String) = guarded {
    if (containers.last() !is Map<*, *>) {
      throw ArgumentProtocolException("A key was written outside a map.")
    }
    if (pendingKey != null) {
      throw ArgumentProtocolException("A key was written without a value.")
    }
    budget.spendText(name)
    if ((containers.last() as? Map<*, *>)?.containsKey(name) == true) {
      throw DropArgumentsException(ArgumentDropReason.DUPLICATE_KEY, describeDuplicate())
    }
    pendingKey = name
  }

  override fun scalar(value: Any?) = writeScalar { value }

  override fun computedScalar(compute: () -> Any?) = writeScalar(compute)

  override fun end() = guarded {
    if (containers.size <= 1) {
      throw ArgumentProtocolException("end() without an open map or list.")
    }
    containers.removeAt(containers.lastIndex)
  }

  override fun reject(reason: ArgumentDropReason, warning: String): Nothing {
    checkNotDropped()
    throw DropArgumentsException(reason, warning).also { failure = it }
  }

  /**
   * Returns the entry's arguments, or re-throws the [DropArgumentsException] a write threw, even if
   * the source caught it.
   *
   * Should only be called after the [ArgumentSource] has completed all writes and closed every
   * nested map and list.
   */
  fun argumentsOrThrow(): Map<String, Any?> {
    checkNotDropped()
    checkComplete()
    return root
  }

  override fun checkComplete() {
    if (containers.size > 1) {
      throw ArgumentProtocolException("A map or list was left open.")
    }
    if (pendingKey != null) {
      throw ArgumentProtocolException("A key was written without a value.")
    }
  }

  private fun begin(container: Any) {
    visitValue()
    add(container)
    containers += container
  }

  /** Enforces the depth limit and spends one value for the value about to be added. */
  private fun visitValue() {
    // A value added while n containers are open has a depth of n.
    if (containers.size > MAX_ARGUMENT_DEPTH) {
      throw DropArgumentsException(
        ArgumentDropReason.INVALID_STRUCTURE,
        DropArgumentsException.STRUCTURE_WARNING,
      )
    }
    budget.spendValue()
  }

  @Suppress("UNCHECKED_CAST")
  private fun add(value: Any?) {
    when (val parent = containers.last()) {
      is ArrayList<*> -> (parent as ArrayList<Any?>) += value
      else -> {
        val key =
          pendingKey ?: throw ArgumentProtocolException("A map value was written without a key.")
        (parent as LinkedHashMap<String, Any?>)[key] = value
        pendingKey = null
      }
    }
  }

  private inline fun writeScalar(compute: () -> Any?) = guarded {
    visitValue()
    add(
      when (val value = compute()) {
        null,
        is Boolean -> value
        // JSON has no NaN or infinity, and Sentry's JSON writer throws for them, which would drop
        // the whole event these arguments are attached to. We record them as strings instead.
        is Number -> if (value.isNonFinite()) budget.spendText(value.toString()) else value
        is CharSequence -> budget.spendText(value)
        is Char -> budget.spendText(value.toString())
        else ->
          throw ArgumentProtocolException("Unsupported scalar of type ${value.javaClass.name}.")
      },
    )
  }

  private inline fun guarded(write: () -> Unit) {
    checkNotDropped()
    try {
      write()
    } catch (e: DropArgumentsException) {
      failure = e
      throw e
    }
  }
}

/** Whether this is a NaN or infinite `Double` or `Float`. */
private fun Number.isNonFinite(): Boolean =
  (this is Double && !isFinite()) || (this is Float && !isFinite())
