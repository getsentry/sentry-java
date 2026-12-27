package io.sentry.android.timber

import android.util.Log
import io.sentry.Breadcrumb
import io.sentry.IScopes
import io.sentry.SentryAttribute
import io.sentry.SentryAttributes
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryLogLevel
import io.sentry.logger.SentryLogParameters
import io.sentry.protocol.Message
import timber.log.Timber

/** Sentry Timber tree which is responsible to capture events via Timber */
@Suppress("TooManyFunctions") // we have to override all methods to be able to tweak logging
public class SentryTimberTree(
  private val scopes: IScopes,
  private val minEventLevel: SentryLevel,
  private val minBreadcrumbLevel: SentryLevel,
  private val minLogLevel: SentryLogLevel = SentryLogLevel.INFO,
) : Timber.Tree() {
  private val pendingTag = ThreadLocal<String?>()

  private companion object {
    private val EMPTY_ARGS = emptyArray<Any?>()
  }

  private fun retrieveTag(): String? {
    val tag = pendingTag.get()
    if (tag != null) {
      this.pendingTag.remove()
    }
    return tag
  }

  /** Log a verbose message with optional format args. */
  override fun v(message: String?, vararg args: Any?) {
    logWithSentry(Log.VERBOSE, null, message, args)
  }

  /** Log a verbose exception and a message with optional format args. */
  override fun v(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.VERBOSE, t, message, args)
  }

  /** Log a verbose exception. */
  override fun v(t: Throwable?) {
    logWithSentry(Log.VERBOSE, t, null, EMPTY_ARGS)
  }

  /** Log a debug message with optional format args. */
  override fun d(message: String?, vararg args: Any?) {
    logWithSentry(Log.DEBUG, null, message, args)
  }

  /** Log a debug exception and a message with optional format args. */
  override fun d(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.DEBUG, t, message, args)
  }

  /** Log a debug exception. */
  override fun d(t: Throwable?) {
    logWithSentry(Log.DEBUG, t, null, EMPTY_ARGS)
  }

  /** Log an info message with optional format args. */
  override fun i(message: String?, vararg args: Any?) {
    logWithSentry(Log.INFO, null, message, args)
  }

  /** Log an info exception and a message with optional format args. */
  override fun i(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.INFO, t, message, args)
  }

  /** Log an info exception. */
  override fun i(t: Throwable?) {
    logWithSentry(Log.INFO, t, null, EMPTY_ARGS)
  }

  /** Log a warning message with optional format args. */
  override fun w(message: String?, vararg args: Any?) {
    logWithSentry(Log.WARN, null, message, args)
  }

  /** Log a warning exception and a message with optional format args. */
  override fun w(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.WARN, t, message, args)
  }

  /** Log a warning exception. */
  override fun w(t: Throwable?) {
    logWithSentry(Log.WARN, t, null, EMPTY_ARGS)
  }

  /** Log an error message with optional format args. */
  override fun e(message: String?, vararg args: Any?) {
    logWithSentry(Log.ERROR, null, message, args)
  }

  /** Log an error exception and a message with optional format args. */
  override fun e(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.ERROR, t, message, args)
  }

  /** Log an error exception. */
  override fun e(t: Throwable?) {
    logWithSentry(Log.ERROR, t, null, EMPTY_ARGS)
  }

  /** Log an assert message with optional format args. */
  override fun wtf(message: String?, vararg args: Any?) {
    logWithSentry(Log.ASSERT, null, message, args)
  }

  /** Log an assert exception and a message with optional format args. */
  override fun wtf(t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(Log.ASSERT, t, message, args)
  }

  /** Log an assert exception. */
  override fun wtf(t: Throwable?) {
    logWithSentry(Log.ASSERT, t, null, EMPTY_ARGS)
  }

  /** Log at `priority` a message with optional format args. */
  override fun log(priority: Int, message: String?, vararg args: Any?) {
    logWithSentry(priority, null, message, args)
  }

  /** Log at `priority` an exception and a message with optional format args. */
  override fun log(priority: Int, t: Throwable?, message: String?, vararg args: Any?) {
    logWithSentry(priority, t, message, args)
  }

  /** Log at `priority` an exception. */
  override fun log(priority: Int, t: Throwable?) {
    logWithSentry(priority, t, null, EMPTY_ARGS)
  }

  // Timber.Tree.prepareLog() always consumes its private ThreadLocal explicitTag and passes it
  // here before doing String.format() or Throwable.printStackTrace(). Capturing the tag here and
  // returning false lets us consume explicitTag without paying Timber's formatting/stack-trace
  // cost.
  override fun isLoggable(tag: String?, priority: Int): Boolean {
    if (tag != null) {
      pendingTag.set(tag)
    }
    return false
  }

  override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
    pendingTag.set(tag)
  }

  private fun logWithSentry(
    priority: Int,
    throwable: Throwable?,
    message: String?,
    args: Array<out Any?>,
  ) {
    // Always invoke super so Timber clears its ThreadLocal explicitTag even on dropped logs,
    // preventing a tag from Timber.tag("x").d(...) from leaking to a subsequent logged call.
    super.log(priority, null as Throwable?)
    val tag = retrieveTag()

    val level = getSentryLevel(priority)
    val logLevel = getSentryLogLevel(priority)
    val shouldCaptureEvent = isLoggable(level, minEventLevel)
    val shouldAddBreadcrumb = isLoggable(level, minBreadcrumbLevel)
    val shouldAddLog = scopes.options.logs.isEnabled && isLoggable(logLevel, minLogLevel)

    if (!shouldCaptureEvent && !shouldAddBreadcrumb && !shouldAddLog) {
      return
    }

    if (message.isNullOrEmpty() && throwable == null) {
      return // Swallow message if it's null and there's no throwable
    }

    val formatted =
      if (shouldCaptureEvent || shouldAddBreadcrumb) formatSentryMessage(message, args) else null

    if (shouldCaptureEvent) {
      captureEvent(level, tag, buildSentryMessage(message, formatted, args), throwable)
    }

    if (shouldAddBreadcrumb) {
      addBreadcrumb(level, message, formatted, throwable)
    }

    if (shouldAddLog) {
      addLog(logLevel, message, tag, throwable, args)
    }
  }

  @Suppress("SpreadOperator")
  private fun formatSentryMessage(message: String?, args: Array<out Any?>): String? =
    if (!message.isNullOrEmpty() && args.isNotEmpty()) {
      message.format(*args)
    } else {
      null
    }

  private fun buildSentryMessage(
    message: String?,
    formatted: String?,
    args: Array<out Any?>,
  ): Message =
    Message().apply {
      this.message = message
      this.formatted = formatted
      this.params = if (args.isNotEmpty()) args.map { it.toString() } else emptyList()
    }

  /** do not log if it's lower than min. required level. */
  private fun isLoggable(level: SentryLevel, minLevel: SentryLevel): Boolean =
    level.ordinal >= minLevel.ordinal

  /** do not log if it's lower than min. required level. */
  private fun isLoggable(level: SentryLogLevel, minLevel: SentryLogLevel): Boolean =
    level.ordinal >= minLevel.ordinal

  /** Captures an event with the given attributes */
  private fun captureEvent(
    sentryLevel: SentryLevel,
    tag: String?,
    msg: Message,
    throwable: Throwable?,
  ) {
    val sentryEvent =
      SentryEvent().apply {
        level = sentryLevel
        throwable?.let { setThrowable(it) }
        tag?.let { setTag("TimberTag", it) }
        message = msg
        logger = "Timber"
      }

    scopes.captureEvent(sentryEvent)
  }

  /** Adds a breadcrumb */
  private fun addBreadcrumb(
    sentryLevel: SentryLevel,
    rawMessage: String?,
    formattedMessage: String?,
    throwable: Throwable?,
  ) {
    val throwableMsg = throwable?.message
    val breadCrumb =
      when {
        rawMessage != null ->
          Breadcrumb().apply {
            level = sentryLevel
            category = "Timber"
            message = formattedMessage ?: rawMessage
          }
        throwableMsg != null -> Breadcrumb.error(throwableMsg).apply { category = "exception" }
        else -> null
      }

    breadCrumb?.let { scopes.addBreadcrumb(it) }
  }

  /** Send a Sentry Logs */
  @Suppress("SpreadOperator")
  private fun addLog(
    sentryLogLevel: SentryLogLevel,
    msg: String?,
    tag: String?,
    throwable: Throwable?,
    args: Array<out Any?>,
  ) {
    val attributes = tag?.let {
      SentryAttributes.of(SentryAttribute.stringAttribute("timber.tag", tag))
    }
    val params = SentryLogParameters.create(attributes)
    params.origin = "auto.log.timber"

    val throwableMsg = throwable?.message
    when {
      msg != null && throwableMsg != null ->
        scopes.logger().log(sentryLogLevel, params, "$msg\n$throwableMsg", *args)
      msg != null -> scopes.logger().log(sentryLogLevel, params, msg, *args)
      throwableMsg != null -> scopes.logger().log(sentryLogLevel, params, throwableMsg, *args)
    }
  }

  /** Converts from Timber priority to SentryLevel. Fallback to SentryLevel.DEBUG. */
  private fun getSentryLevel(priority: Int): SentryLevel =
    when (priority) {
      Log.ASSERT -> SentryLevel.FATAL
      Log.ERROR -> SentryLevel.ERROR
      Log.WARN -> SentryLevel.WARNING
      Log.INFO -> SentryLevel.INFO
      Log.DEBUG -> SentryLevel.DEBUG
      Log.VERBOSE -> SentryLevel.DEBUG
      else -> SentryLevel.DEBUG
    }

  /** Converts from Timber priority to SentryLogLevel. Fallback to SentryLogLevel.DEBUG. */
  private fun getSentryLogLevel(priority: Int): SentryLogLevel {
    return when (priority) {
      Log.ASSERT -> SentryLogLevel.FATAL
      Log.ERROR -> SentryLogLevel.ERROR
      Log.WARN -> SentryLogLevel.WARN
      Log.INFO -> SentryLogLevel.INFO
      Log.DEBUG -> SentryLogLevel.DEBUG
      Log.VERBOSE -> SentryLogLevel.TRACE
      else -> SentryLogLevel.DEBUG
    }
  }
}
