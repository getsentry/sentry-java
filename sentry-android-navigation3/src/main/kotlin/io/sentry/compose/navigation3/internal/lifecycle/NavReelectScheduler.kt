package io.sentry.compose.navigation3.internal.lifecycle

import android.os.Handler
import android.os.Looper
import io.sentry.ILogger
import io.sentry.ScopesAdapter
import io.sentry.SentryLevel

/** Runs a deferred reelection of a nav root's active contributor. */
internal fun interface NavReelectScheduler {
  fun post(action: Runnable)
}

/**
 * Posts actions to the main thread's [Handler], created on the first [post].
 *
 * Runs actions synchronously when there is no main [Looper], such as in plain JVM unit tests, and
 * logs that once at DEBUG.
 *
 * Not thread-safe: call [post] from the main thread only.
 */
internal class MainHandlerNavReelectScheduler(
  private val logger: () -> ILogger = { ScopesAdapter.getInstance().options.logger },
) : NavReelectScheduler {

  private var handler: Handler? = null

  private var loggedMissingLooper = false

  override fun post(action: Runnable) {
    val handler = handler ?: Looper.getMainLooper()?.let { Handler(it) }?.also { handler = it }
    if (handler != null) {
      handler.post(action)
      return
    }
    if (!loggedMissingLooper) {
      loggedMissingLooper = true
      logger().log(SentryLevel.DEBUG, "No main Looper; running Nav3 reelections synchronously.")
    }
    action.run()
  }
}
