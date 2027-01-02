package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertWithMessage
import java.io.File
import java.security.MessageDigest
import org.junit.Test

/**
 * Checks the device check record against the golden files and the [goldenScenarios].
 *
 * The device check script adds a line to the record when a device's decision log matches a golden
 * transcript (see "Device checks" in this package's `TESTING.md`). These tests fail if a transcript
 * has changed since its line was written, or if a scenario has neither a recorded device check of
 * each of its transcripts nor a reason for having none.
 */
class NavStatePublishingDeviceChecksTest {

  @Test
  fun `every recorded device check matches the current transcript of its golden file`() {
    val goldenFileNames = goldenFileNames()

    val outdated =
      recordedDeviceChecks()
        .filter { check ->
          check.goldenFileName !in goldenFileNames ||
            check.transcriptHash != hashOfTranscript(check.goldenFileName, check.apiLevel)
        }
        .map { "${it.goldenFileName} on API ${it.apiLevel}" }

    assertWithMessage(
        "Device checks recorded in $DEVICE_CHECK_RECORD_PATH whose golden file is gone, or whose " +
          "transcript has changed since the device check passed. For each, run $SCRIPT with the " +
          "golden file's name on a device with that API level, or delete the line from the record.",
      )
      .that(outdated)
      .isEmpty()
  }

  @Test
  fun `every transcript of a scenario whose device check is Recorded has a recorded device check`() {
    val recorded = recordedDeviceChecks()

    val unchecked =
      goldenScenarios
        .filter { it.deviceCheck is DeviceCheck.Recorded }
        .flatMap { scenario ->
          goldenTranscripts(scenario.name)
            .filter { transcript ->
              recorded.none {
                it.goldenFileName == scenario.name && it.apiLevel in transcript.apiLevels
              }
            }
            .map { "${scenario.name} on ${describe(it.apiLevels)}" }
        }

    assertWithMessage(
        "Transcripts of scenarios with DeviceCheck.Recorded that have no device check in " +
          "$DEVICE_CHECK_RECORD_PATH. For each, run $SCRIPT with the golden file's name on a " +
          "device with a matching API level. If no device check of the scenario can be recorded, " +
          "pass DeviceCheck.NotChecked with the reason.",
      )
      .that(unchecked)
      .isEmpty()
  }

  @Test
  fun `no scenario whose device check is NotChecked has a recorded device check`() {
    val recordedGoldenFileNames = recordedDeviceChecks().map { it.goldenFileName }.toSet()

    val contradicted =
      goldenScenarios
        .filter { it.deviceCheck is DeviceCheck.NotChecked && it.name in recordedGoldenFileNames }
        .map { it.name }

    assertWithMessage(
        "Scenarios with DeviceCheck.NotChecked that have a device check in " +
          "$DEVICE_CHECK_RECORD_PATH. Pass DeviceCheck.Recorded instead.",
      )
      .that(contradicted)
      .isEmpty()
  }

  /** A passing device check, as a line of the record at [DEVICE_CHECK_RECORD_PATH] states it. */
  private class RecordedDeviceCheck(
    val goldenFileName: String,
    val apiLevel: Int,
    val transcriptHash: String,
  )

  private companion object {

    const val SCRIPT = "scripts/check-nav3-golden-transcripts-on-device.py"

    /**
     * The lines of the record: tab-separated, with a golden file's name, an API level, a date, and
     * a transcript hash, in that order, and `#` before a comment. The script's docstring is the
     * reference for the format.
     */
    fun recordedDeviceChecks(): List<RecordedDeviceCheck> {
      val record = File(DEVICE_CHECK_RECORD_PATH)
      if (!record.exists()) {
        return emptyList()
      }
      return record
        .readLines()
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { line ->
          val fields = line.split('\t')
          RecordedDeviceCheck(
            goldenFileName = fields[0],
            apiLevel = fields[1].toInt(),
            transcriptHash = fields[3],
          )
        }
    }

    /**
     * The hash that the script records for the transcript that the golden file named
     * [goldenFileName] holds for [apiLevel]: the SHA-256 hash, in hexadecimal, of the transcript's
     * event lines, filter lines, and change lines, as the golden file has them, each followed by a
     * line feed, in UTF-8.
     */
    fun hashOfTranscript(goldenFileName: String, apiLevel: Int): String {
      val transcript = goldenTranscripts(goldenFileName).single { apiLevel in it.apiLevels }
      val digest = MessageDigest.getInstance("SHA-256")
      transcript.lines
        .filter {
          it.startsWith(TRANSCRIPT_EVENT_LINE_PREFIX) ||
            it.startsWith(TRANSCRIPT_CHANGE_LINE_INDENT + CHANGE_LINE_PREFIX)
        }
        .forEach { digest.update("$it\n".toByteArray(Charsets.UTF_8)) }
      return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun describe(apiLevels: IntRange): String =
      when {
        apiLevels.first > 1 -> "API ${apiLevels.first}+"
        apiLevels.last < Int.MAX_VALUE -> "an API level below ${apiLevels.last + 1}"
        else -> "any API level"
      }
  }
}
