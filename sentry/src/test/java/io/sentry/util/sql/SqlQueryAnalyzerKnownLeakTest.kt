package io.sentry.util.sql

import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.Test

/**
 * Leaks of the unchanged grammar: a declared secret of a corpus case (`sql/analyzer-cases.json`)
 * leaks when it appears whole in the text, summary or stored procedure. Every leaking secret must
 * be listed with its case in `sql/known-leaks.txt`, so a sync that adds a leak fails here, also in
 * a case that already leaks another secret. A listed secret that no longer leaks fails too, so the
 * list only shrinks: once removed, a fixed leak that returns fails as a new leak. The grammar is
 * pinned, so this fails only on the sync or change that fixes the leak.
 *
 * Cases are analyzed without the integrations' length limits (32 KiB for JDBC, 8 KiB for Android
 * SQLite), as a cut can hide a leak; the grammar's own 32 KiB output cap still applies. Every case
 * must also give a text: `null` text means an internal failure, which would hide a leak.
 */
class SqlQueryAnalyzerKnownLeakTest {

  @Test
  fun `exactly the listed secrets leak`() {
    val known = readKnownLeaks()
    val failed = mutableListOf<String>()
    val leaking = mutableSetOf<String>()
    for (case in SqlAnalyzerCorpus.readCases()) {
      val query = SqlQueryAnalyzer.analyze(case.input, case.dbSystemName, Int.MAX_VALUE)
      if (query.queryText == null) failed += case.id
      val values = listOfNotNull(query.queryText, query.querySummary, query.storedProcedureName)
      for (secret in case.secrets) {
        if (values.any { it.contains(secret) }) leaking += "${case.id} $secret"
      }
    }

    assertWithMessage("cases without text, so the analyzer failed internally")
      .that(failed)
      .isEmpty()
    assertWithMessage("secrets that leak but are not listed in %s", KNOWN_LEAKS)
      .that((leaking - known).sorted())
      .isEmpty()
    assertWithMessage("listed secrets that no longer leak; remove them from %s", KNOWN_LEAKS)
      .that((known - leaking).sorted())
      .isEmpty()
  }

  /** Each line is `<case id> <secret>`; a secret may contain spaces, a case id does not. */
  private fun readKnownLeaks(): Set<String> =
    SqlAnalyzerCorpus.resource(KNOWN_LEAKS)
      .bufferedReader()
      .readLines()
      .map { it.trim() }
      .filter { it.isNotEmpty() && !it.startsWith("#") }
      .onEach { check(' ' in it) { "$KNOWN_LEAKS: '$it' is not '<case id> <secret>'" } }
      .toSet()

  private companion object {
    const val KNOWN_LEAKS = "sql/known-leaks.txt"
  }
}
