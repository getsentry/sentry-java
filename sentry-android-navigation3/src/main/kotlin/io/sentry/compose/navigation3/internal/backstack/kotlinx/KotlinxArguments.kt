package io.sentry.compose.navigation3.internal.backstack.kotlinx

import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentWriteResult
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason.Companion.ARGUMENT_DROP_REASON_KEY
import kotlinx.serialization.KSerializer

/** Builds arguments from back stack entries using kotlinx.serialization. */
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
   * If the entry breaks an argument limit or can't be encoded, reports why to [onFailure] and
   * returns only the reason under [ARGUMENT_DROP_REASON_KEY], e.g., `{"dropped_by_sentry":
   * "encoding_failed"}`. A host app mapper that copies or filters the arguments then passes the
   * reason on as an ordinary argument.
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
