package io.sentry.util.sql

import com.google.common.truth.Truth.assertWithMessage
import io.sentry.JsonObjectReader
import io.sentry.vendor.gson.stream.JsonWriter
import java.io.File
import java.io.InputStreamReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import kotlin.test.Test

/**
 * Pins the analyzer's output for every corpus case (`sql/analyzer-cases.json`) in
 * `sql/analyzer-snapshot.json`: a sync or change that alters a query text, summary or stored
 * procedure fails here, and the regenerated snapshot's diff lists those behaviour changes. Leaks
 * are [SqlQueryAnalyzerKnownLeakTest]'s concern; this test fails on any change, leak or not.
 *
 * `./gradlew :sentry:updateSqlAnalyzerSnapshot` runs this test with [UPDATE_PROPERTY] set to the
 * snapshot's source path, and it rewrites the file instead of comparing.
 *
 * The output for the cases adapted from OpenTelemetry derives from them, so the snapshot carries
 * the corpus's attribution, after [ATTRIBUTION_LEAD]. The comparison covers it too.
 */
class SqlQueryAnalyzerSnapshotTest {

  @Test
  fun `the analyzer output matches the snapshot`() {
    val corpus = SqlAnalyzerCorpus.read()
    val attribution = listOf(ATTRIBUTION_LEAD) + corpus.attribution
    val actual = LinkedHashMap<String, Output>()
    for (case in corpus.cases) {
      val query = SqlQueryAnalyzer.analyze(case.input, case.dbSystemName, Int.MAX_VALUE)
      actual[case.id] = Output(query.queryText, query.querySummary, query.storedProcedureName)
    }

    val target = System.getProperty(UPDATE_PROPERTY)
    if (target != null) {
      File(target).writeText(write(attribution, actual), StandardCharsets.UTF_8)
      return
    }
    val snapshot = read()
    assertWithMessage("attribution of %s differs from %s; run %s", SNAPSHOT, CASES, REGENERATE)
      .that(snapshot.attribution)
      .isEqualTo(attribution)
    val expected = snapshot.outputs
    val changed =
      (actual.keys + expected.keys)
        .filter { actual[it] != expected[it] }
        .map {
          "$it\n  snapshot: ${expected[it]}\n  actual:   ${actual[it]}"
        }
    assertWithMessage(
        "analyzer output differs from %s; run %s and list the diff's changes as behaviour changes",
        SNAPSHOT,
        REGENERATE,
      )
      .that(changed)
      .isEmpty()
  }

  private data class Output(val text: String?, val summary: String?, val storedProcedure: String?)

  private class Snapshot(val attribution: List<String>, val outputs: Map<String, Output>)

  private fun write(attribution: List<String>, outputs: Map<String, Output>): String {
    val out = StringWriter()
    JsonWriter(out).use { writer ->
      writer.setIndent("  ")
      writer.beginObject()
      writer.name("attribution").beginArray()
      for (line in attribution) writer.value(line)
      writer.endArray()
      writer.name("regenerate").value(REGENERATE)
      writer.name("cases").beginObject()
      for ((id, output) in outputs) {
        writer.name(id).beginObject()
        writer.name("text").value(output.text)
        writer.name("summary").value(output.summary)
        writer.name("storedProcedure").value(output.storedProcedure)
        writer.endObject()
      }
      writer.endObject()
      writer.endObject()
    }
    return out.toString() + "\n"
  }

  private fun read(): Snapshot {
    val attribution = mutableListOf<String>()
    val outputs = LinkedHashMap<String, Output>()
    JsonObjectReader(
        InputStreamReader(SqlAnalyzerCorpus.resource(SNAPSHOT), StandardCharsets.UTF_8),
      )
      .use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
          when (val key = reader.nextName()) {
            "attribution" -> {
              reader.beginArray()
              while (reader.hasNext()) attribution += reader.nextString()
              reader.endArray()
            }
            "regenerate" -> reader.nextString()
            "cases" -> {
              reader.beginObject()
              while (reader.hasNext()) outputs[reader.nextName()] = readOutput(reader)
              reader.endObject()
            }
            else -> error("$SNAPSHOT: unknown top-level key '$key'")
          }
        }
        reader.endObject()
      }
    return Snapshot(attribution, outputs)
  }

  private fun readOutput(reader: JsonObjectReader): Output {
    val values = mutableMapOf<String, String?>()
    reader.beginObject()
    while (reader.hasNext()) {
      val key = reader.nextName()
      check(key in FIELDS) { "$SNAPSHOT: unknown key '$key'" }
      values[key] = reader.nextStringOrNull()
    }
    reader.endObject()
    check(values.keys == FIELDS) { "$SNAPSHOT: an entry misses ${FIELDS - values.keys}" }
    return Output(values["text"], values["summary"], values["storedProcedure"])
  }

  private companion object {
    const val SNAPSHOT = "sql/analyzer-snapshot.json"
    const val CASES = SqlAnalyzerCorpus.CASES
    const val ATTRIBUTION_LEAD =
      "The output for the cases of analyzer-cases.json adapted from OpenTelemetry derives from " +
        "those cases; their source there names the origin."
    const val UPDATE_PROPERTY = "sentry.sql.analyzerSnapshot.update"
    const val REGENERATE = "./gradlew :sentry:updateSqlAnalyzerSnapshot"
    val FIELDS = setOf("text", "summary", "storedProcedure")
  }
}
