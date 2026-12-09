package io.sentry.compose.navigation3.internal.common

import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import java.util.Collections
import java.util.IdentityHashMap

/**
 * An [ArgumentSource] for writing [the argument map][arguments] produced by a host app to an
 * [ArgumentSink].
 *
 * Nested maps are traversed recursively, collections and arrays become lists, and enums use
 * [Enum.name]. Map keys and unsupported values are stringified; unsupported types are reported to
 * [onUnsupportedValue].
 *
 * Traversal and string conversion may invoke host app code.
 *
 * **Rejects cycles**
 *
 * A map, collection, or array that contains itself, directly or through nested values, is a cycle,
 * which this source [rejects][ArgumentSink.reject] as an `INVALID_STRUCTURE` rather than writing
 * the same object again until the depth limit is reached.
 *
 * An object that appears more than once without containing itself is written each time.
 */
internal class HostArgumentSource(
  private val arguments: Map<*, *>,
  private val onUnsupportedValue: (typeName: String?) -> Unit,
) : ArgumentSource {

  override fun writeTo(sink: ArgumentSink) {
    Traversal(sink).writeEntries(arguments)
  }

  /** Writes [arguments] to [sink] once, tracking the containers being written. */
  private inner class Traversal(private val sink: ArgumentSink) {

    /** The maps, collections, and arrays being written, by identity, starting with [arguments]. */
    private val open: MutableSet<Any> =
      Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).apply { add(arguments) }

    fun writeEntries(map: Map<*, *>) {
      for ((key, value) in map) {
        val name = key.toString()
        sink.key(name) { duplicateKeyWarning(map, key, name) }
        write(value)
      }
    }

    private fun write(value: Any?) {
      val collection = value?.asCollectionOrNull()
      when {
        value is Map<*, *> -> writeContainer(value, sink::beginMap) { writeEntries(value) }
        collection != null ->
          writeContainer(value, sink::beginList) {
            // Iterated without reading the collection's size, which the host app controls.
            for (element in collection) {
              write(element)
            }
          }
        // Computed only once the sink has checked the value fits, as it may run host app code.
        else -> sink.computedScalar { scalarOf(value) }
      }
    }

    private inline fun writeContainer(
      container: Any,
      begin: () -> Unit,
      writeContents: () -> Unit,
    ) {
      // Begun before the cycle check, so that the sink's depth and value limits take precedence:
      // the values they spend come from a budget that later entries share.
      begin()
      if (!open.add(container)) {
        sink.reject(
          ArgumentDropReason.INVALID_STRUCTURE,
          DropArgumentsException.STRUCTURE_WARNING,
        )
      }
      writeContents()
      open.remove(container)
      sink.end()
    }
  }

  private fun scalarOf(value: Any?): Any? =
    when (value) {
      null,
      is Boolean,
      is Number,
      is CharSequence,
      is Char -> value
      is Enum<*> -> value.name
      else -> {
        onUnsupportedValue(value::class.simpleName)
        value.toString()
      }
    }

  /**
   * Names only the colliding keys' types, as the keys themselves may contain host data. Collisions
   * are rare, so we re-scan [map] instead of tracking the original keys of every map.
   */
  private fun duplicateKeyWarning(map: Map<*, *>, key: Any?, name: String): String {
    val otherKey = map.keys.firstOrNull { it !== key && it.toString() == name }
    return "A Nav3 map key (${key?.let { it::class.simpleName }}) stringifies to the same string " +
      "as another key (${otherKey?.let { it::class.simpleName }}). Dropping this entry's arguments."
  }
}

/** Returns this collection, this array as a list, or `null` if it's neither. */
private fun Any.asCollectionOrNull(): Collection<*>? =
  when (this) {
    is Collection<*> -> this
    is Array<*> -> asList()
    is BooleanArray -> asList()
    is ByteArray -> asList()
    is ShortArray -> asList()
    is IntArray -> asList()
    is LongArray -> asList()
    is FloatArray -> asList()
    is DoubleArray -> asList()
    is CharArray -> asList()
    else -> null
  }
