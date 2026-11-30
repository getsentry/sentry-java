package io.sentry.compose.navigation3.internal.backstack.kotlinx

import java.lang.reflect.InvocationTargetException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializerOrNull

/**
 * Returns [type]'s serializer, or `null` if unavailable, including when type arguments are needed.
 * Extends [serializerOrNull] to support private `@Serializable` objects. Also supports built-in
 * types and unannotated enums.
 *
 * May execute serializer code and throw. What that code throws through reflection, including fatal
 * errors such as [OutOfMemoryError], arrives wrapped in an [InvocationTargetException].
 */
@Suppress("SwallowedException")
internal fun reflectiveSerializerOrNull(type: Class<*>): KSerializer<*>? =
  try {
    serializerOrNull(type)
  } catch (_: IllegalAccessException) {
    // kotlinx.serialization reads a serializable object's INSTANCE field without making it
    // accessible, which will fail for private objects.
    privateObjectSerializerOrNull(type)
  }

/**
 * Uses reflection to look up the serializer of a private `@Serializable object` through the members
 * the serialization compiler plugin generates for it. (kotlinx.serialization's consumer R8 rules
 * keep both members.) kotlinx.serialization's own object lookup reads the same two members, so this
 * fallback can break only if that lookup breaks too.
 *
 * Propagates any exception thrown by the reflective lookup.
 */
private fun privateObjectSerializerOrNull(type: Class<*>): KSerializer<*>? {
  val instance = type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
  return type.getDeclaredMethod("serializer").apply { isAccessible = true }.invoke(instance)
    as? KSerializer<*>
}
