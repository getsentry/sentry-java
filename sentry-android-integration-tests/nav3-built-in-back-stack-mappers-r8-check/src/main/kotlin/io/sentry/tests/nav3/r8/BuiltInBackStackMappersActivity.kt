package io.sentry.tests.nav3.r8

import android.os.Bundle
import android.util.Log
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import io.sentry.Sentry
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import kotlinx.coroutines.delay

/**
 * Shows every [Expectation]'s key as one back stack to `SentryNavEffect` with the built-in mapper
 * named by the [MAPPER_EXTRA] intent extra (`BackStackEntryMapper.SerialName` by default), and
 * shows a report of the names, reasons, and arguments it records.
 *
 * Only one `SentryNavEffect` records an Activity's back stack, so each mapper needs its own launch.
 *
 * An exception crashes the Activity, so the tests in
 * nav3-built-in-back-stack-mappers-r8-check-tests fail for lack of a report.
 */
class BuiltInBackStackMappersActivity : ComponentActivity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // Before the mapper's first map() call, which runs its compatibility check.
    val mapperName = intent.getStringExtra(MAPPER_EXTRA) ?: SERIAL_NAME
    val includeProperties =
      when (mapperName) {
        SERIAL_NAME -> false
        SERIAL_NAME_AND_PROPERTIES -> true
        else -> error("Unknown $MAPPER_EXTRA: $mapperName")
      }
    val mapper =
      if (includeProperties) {
        BackStackEntryMapper.SerialNameAndProperties
      } else {
        BackStackEntryMapper.SerialName
      }

    val logger = RecordingLogger()
    val recorder = BackStackRecorder()
    initSentry(this, logger, recorder)

    val expectations =
      listOf(
        Expectation("string", "home", null, setOf(ENTRY_NOT_ANNOTATED)),
        Expectation(
          "non-serializable class",
          NotSerializable("1"),
          null,
          setOf(ENTRY_NOT_ANNOTATED),
        ),
        Expectation("unannotated enum", UnannotatedEnum.A, null, setOf(ENTRY_NOT_ANNOTATED)),
      ) + serializableExpectations()
    val backStack = expectations.map { it.key }
    val options = SentryNavOptions {
      enableNavigationTransactions = false
      maxCapturedBackStackEntries = backStack.size
    }

    setContent {
      SentryNavEffect(backStack, mapper, options)

      LaunchedEffect(Unit) {
        var recorded: List<RecordedEntry>? = null
        // Polls until SentryNavEffect has written the back stack to the scope, which it
        // does once it holds the Activity's nav lease.
        for (attempt in 1..RECORD_ATTEMPTS) {
          recorded = recorder.recordedBackStack { Sentry.captureMessage(it) }
          if (recorded != null) break
          delay(RECORD_RETRY_MILLIS)
        }
        report(
          mapperName,
          includeProperties,
          expectations,
          recorded?.reversed(),
          logger,
          recorder.lastEventSummary,
        )
      }
    }
  }

  private fun report(
    mapperName: String,
    includeProperties: Boolean,
    expectations: List<Expectation>,
    recorded: List<RecordedEntry>?,
    logger: RecordingLogger,
    lastEventSummary: String,
  ) {
    val lines = mutableListOf("MAPPER=$mapperName")
    var failures = 0

    if (recorded?.size != expectations.size) {
      failures++
      lines +=
        "FAIL SentryNavEffect recorded ${recorded?.size ?: "no"} back stack entries " +
          "(expected ${expectations.size}; $lastEventSummary)"
    } else {
      expectations.zip(recorded).forEach { (expectation, entry) ->
        val unnamed = entry.name == UNKNOWN
        val namedAsExpected =
          expectation.expected != null &&
            entry.name == "/${expectation.expected}" &&
            entry.unknownEntryReason == null
        val unnamedAsExpected =
          unnamed && entry.unknownEntryReason in expectation.unknownEntryReasons
        // SerialName returns no arguments, and an unnamed entry has none with either mapper.
        val expectedArguments =
          if (includeProperties && !unnamed) expectation.expectedArguments else null
        val argumentsAsExpected = entry.arguments == expectedArguments
        val passed = argumentsAsExpected && (namedAsExpected || unnamedAsExpected)
        val fellBack = expectation.expected != null && unnamedAsExpected

        if (!passed) failures++

        lines +=
          "${if (passed) "PASS" else "FAIL"} ${expectation.label} " +
            "(runtime class ${expectation.key.javaClass.name}): " +
            "expected=${expectation.expected?.let { "/$it" } ?: UNKNOWN} actual=${entry.name}" +
            (if (!argumentsAsExpected) {
              " arguments=${entry.arguments} (expected $expectedArguments)"
            } else {
              ""
            }) +
            (if (unnamed) {
              " reason=${entry.unknownEntryReason} (expected ${expectation.unknownEntryReasons})"
            } else if (entry.unknownEntryReason != null) {
              " reason=${entry.unknownEntryReason} (expected none)"
            } else {
              ""
            }) +
            if (fellBack) " (INFO: fell back to $UNKNOWN, also accepted)" else ""
      }
    }

    for (check in minificationChecks() + compatibilityLogChecks(logger)) {
      if (!check.passed) failures++
      lines += "${if (check.passed) "PASS" else "FAIL"} ${check.description}"
    }

    lines += "RESULT=${if (failures == 0) "PASS" else "FAIL ($failures)"}"
    lines.forEach { Log.i(TAG, it) }
    setContentView(TextView(this).apply { text = lines.joinToString("\n") })
  }

  companion object {
    /**
     * The intent extra that names the mapper to check: [SERIAL_NAME] (the default) or
     * [SERIAL_NAME_AND_PROPERTIES].
     */
    const val MAPPER_EXTRA = "mapper"
    const val SERIAL_NAME = "SerialName"
    const val SERIAL_NAME_AND_PROPERTIES = "SerialNameAndProperties"

    private const val TAG = "NAV3_R8_CHECK"
    private const val UNKNOWN = "/unknown"
    private const val RECORD_ATTEMPTS = 50
    private const val RECORD_RETRY_MILLIS = 100L
  }
}

/** A check of the build or the SDK's state, besides an [Expectation]. */
class Check(val description: String, val passed: Boolean)

/**
 * A back stack key and the name `SentryNavEffect` should record for it with
 * [BackStackEntryMapper.SerialName], or `null` if it should be unnamed, with one of
 * [unknownEntryReasons]. [expectedArguments] are the arguments it should record for a named key
 * with [BackStackEntryMapper.SerialNameAndProperties], or `null` if none.
 *
 * A key with an [expected] name may also have [unknownEntryReasons], if neither
 * kotlinx.serialization nor R8 guarantees whether it can be named. It may then instead be recorded
 * as `/unknown`, with one of those reasons.
 */
class Expectation(
  val label: String,
  val key: Any,
  val expected: String?,
  val unknownEntryReasons: Set<String> = emptySet(),
  val expectedArguments: Map<String, Any?>? = null,
) {
  init {
    require(expected != null || unknownEntryReasons.isNotEmpty()) {
      "$label: an unnamed key must have the reasons it may be unnamed with."
    }
  }
}

data class NotSerializable(val id: String)

enum class UnannotatedEnum {
  A,
}
