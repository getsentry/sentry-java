package io.sentry.util.sql

import io.sentry.JsonObjectReader
import io.sentry.vendor.gson.stream.JsonToken
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * The SQL analyzer corpus in `sql/analyzer-cases.json`, read by [SqlQueryAnalyzerKnownLeakTest] and
 * [SqlQueryAnalyzerSnapshotTest].
 */
internal object SqlAnalyzerCorpus {
  const val CASES = "sql/analyzer-cases.json"
  private val KEYS = setOf("id", "dialect", "input", "secrets", "source")
  private val SOURCE = Regex("sentry|otel-java:\\w+#.+|otel-dotnet:[^#]+#.+")

  class Case(
    val id: String,
    val dbSystemName: String?,
    val input: String,
    val secrets: List<String>,
  )

  /** The file's cases and the license header of its adapted upstream cases. */
  class Corpus(val attribution: List<String>, val cases: List<Case>)

  fun readCases(): List<Case> = read().cases

  /**
   * Rejects anything that would silently weaken a case: unknown or missing keys, unknown dialects.
   */
  fun read(): Corpus {
    var attribution = emptyList<String>()
    val cases = mutableListOf<Case>()
    JsonObjectReader(InputStreamReader(resource(CASES), StandardCharsets.UTF_8)).use { reader ->
      reader.beginObject()
      while (reader.hasNext()) {
        when (val key = reader.nextName()) {
          // The license header of the adapted upstream cases: JSON has no comments.
          "attribution" -> attribution = readStrings(reader, key)
          "cases" -> {
            reader.beginArray()
            while (reader.hasNext()) {
              val case = readCase(reader)
              check(cases.none { it.id == case.id }) { "$CASES: duplicate id '${case.id}'" }
              cases += case
            }
            reader.endArray()
          }
          else -> error("$CASES: unknown top-level key '$key'")
        }
      }
      reader.endObject()
    }
    check(attribution.isNotEmpty()) { "$CASES has no attribution" }
    check(cases.isNotEmpty()) { "$CASES has no cases" }
    return Corpus(attribution, cases)
  }

  fun resource(name: String): InputStream =
    checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "$name not found" }

  private fun readCase(reader: JsonObjectReader): Case {
    val values = mutableMapOf<String, Any>()
    reader.beginObject()
    while (reader.hasNext()) {
      val key = reader.nextName()
      check(key !in values) { "$CASES: duplicate key '$key' in case ${values["id"]}" }
      values[key] =
        when (key) {
          "id",
          "dialect",
          "input",
          "source" -> readString(reader, key)
          "secrets" -> readStrings(reader, key)
          else -> error("$CASES: unknown key '$key' in case ${values["id"]}")
        }
    }
    reader.endObject()
    val id = values["id"] as String?
    check(values.keys == KEYS) { "$CASES: case '$id' misses ${KEYS - values.keys}" }
    check(SOURCE.matches(values["source"] as String)) { "$CASES: case '$id': bad source" }
    @Suppress("UNCHECKED_CAST") val secrets = values["secrets"] as List<String>
    check(secrets.isNotEmpty()) { "$CASES: case '$id' declares no secrets" }
    return Case(
      id!!,
      toDbSystemName(values["dialect"] as String),
      values["input"] as String,
      secrets,
    )
  }

  /**
   * The file names dialects by the `db.system` the integrations report; the analyzer takes the
   * semconv `db.system.name`, as [SqlSpanData] passes it. `CONSERVATIVE` is an unknown database. A
   * value with no mapping is a typo, not an unknown database.
   */
  private fun toDbSystemName(dialect: String): String? {
    if (dialect == "CONSERVATIVE") return null
    return checkNotNull(SqlSpanData.toDbSystemName(dialect)) { "unknown dialect '$dialect'" }
  }

  private fun readString(reader: JsonObjectReader, key: String): String {
    check(reader.peek() == JsonToken.STRING) { "'$key' must be a string" }
    return reader.nextString()
  }

  private fun readStrings(reader: JsonObjectReader, key: String): List<String> {
    val values = mutableListOf<String>()
    reader.beginArray()
    while (reader.hasNext()) values += readString(reader, key)
    reader.endArray()
    return values
  }
}
