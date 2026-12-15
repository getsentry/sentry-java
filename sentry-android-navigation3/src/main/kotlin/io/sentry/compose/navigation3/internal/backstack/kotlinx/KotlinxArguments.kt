package io.sentry.compose.navigation3.internal.backstack.kotlinx

import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentWriteResult
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason.Companion.ARGUMENT_DROP_REASON_KEY
import kotlinx.serialization.KSerializer

/**
 * Builds arguments from back stack entries using kotlinx.serialization.
 *
 * **Encoding and argument limits**
 *
 * Under the hood, this object joins two parts of our argument protocol that don't know about each
 * other:
 *
 * - [KotlinxPropertiesEncoder], which understands serializers but not how arguments are stored.
 *
 * - [TreeArgumentSink], which enforces argument limits and builds an entry's argument map but knows
 *   nothing about kotlinx.serialization.
 *
 * Combining the two lets us use the same argument limits with our built-in mapper(s) that apply to
 * a host app's custom mappers.
 */
internal object KotlinxArguments {

  /**
   * The arguments of an entry whose properties can't be encoded, e.g., because the app's
   * kotlinx.serialization version doesn't support the properties encoder.
   */
  val UNENCODABLE: Map<String, Any?> = droppedFor(ArgumentDropReason.ENCODING_FAILED)

  /**
   * Returns [backStackEntry]'s properties, encoded with [serializer] and an [ArgumentBudget] of
   * their own.
   *
   * **Error reporting**
   *
   * If the entry's properties violate an argument limitation or can't be encoded, the reason for
   * the violation is reported to [onFailure] and this method returns a map containing only that
   * reason under [ARGUMENT_DROP_REASON_KEY], e.g., `{"dropped_by_sentry": "encoding_failed"}`.
   *
   * The violation reason is an ordinary argument, which means it will survive if a host app mapper
   * copies or filters the returned arguments. (Otherwise, Sentry would wrongly record the entry as
   * having no arguments instead of having dropped its arguments.)
   */
  fun encode(
    backStackEntry: Any,
    serializer: KSerializer<Any>,
    onFailure: (Throwable) -> Unit,
  ): Map<String, Any?> {
    val result =
      try {
        TreeArgumentSink(ArgumentBudget()).write {
          KotlinxPropertiesEncoder.encode(serializer, backStackEntry, it)
        }
      } catch (e: LinkageError) {
        // write() rethrows LinkageErrors as fatal. This one may be specific to the entry's
        // serializers, which a compatibility check can't exercise, so we drop only its properties.
        ArgumentWriteResult.Failed(e)
      }

    return when (result) {
      is ArgumentWriteResult.Written -> result.arguments
      is ArgumentWriteResult.Dropped -> {
        onFailure(result.drop)
        droppedFor(result.drop.reason)
      }
      is ArgumentWriteResult.Failed -> {
        onFailure(result.cause)
        UNENCODABLE
      }
    }
  }

  private fun droppedFor(reason: ArgumentDropReason): Map<String, Any?> =
    mapOf(ARGUMENT_DROP_REASON_KEY to reason.serializedValue)
}
