package io.sentry.vendor.otel.sql;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Entry point into the vendored OpenTelemetry SQL grammar, whose generated lexer is package-private.
 * Only {@link io.sentry.util.sql.SqlQueryAnalyzer} calls it.
 */
@ApiStatus.Internal
public final class OtelSqlSanitizer {

  private OtelSqlSanitizer() {}

  /**
   * Runs the grammar on {@code sql}. Does not throw a {@link RuntimeException}: an internal failure
   * of the grammar gives a result without text, summary or stored procedure, so the span gets no
   * query data. {@link Error}s propagate.
   */
  public static @NotNull SqlQuery sanitize(
      final @NotNull String sql, final @NotNull SqlDialect dialect) {
    try {
      return AutoSqlSanitizer.sanitize(sql, dialect);
    } catch (RuntimeException e) {
      // Broad because the grammar and the lexer generated from it are upstream-owned code we do
      // not edit, so we cannot know what a bug in them throws. Failing closed must neither fail
      // the user's query nor return unsanitized text. The input is never logged: it may contain
      // the values the grammar exists to remove. In production a failure shows only as a span
      // without query data; the corpus tests catch grammar failures in CI.
      return SqlQuery.create(null, null, null);
    }
  }
}
