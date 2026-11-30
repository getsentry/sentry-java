package io.sentry.compose.navigation3.internal.backstack

import io.sentry.compose.navigation3.internal.common.ArgumentSink
import io.sentry.compose.navigation3.internal.common.ArgumentSource

/**
 * Arguments that write themselves with [write], like `SerialNameAndProperties`'s. Read as a map,
 * they hold only [entries], which differ from what they write unless a test sets them.
 */
internal class SelfWritingArguments(
  override val entries: Set<Map.Entry<String, Any?>> = mapOf("read" to "as a map").entries,
  private val write: (ArgumentSink) -> Unit,
) : AbstractMap<String, Any?>(), ArgumentSource {

  override fun writeTo(sink: ArgumentSink) {
    write(sink)
  }
}
