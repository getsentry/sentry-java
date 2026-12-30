package io.sentry;

import io.sentry.metrics.MetricsUnit;
import io.sentry.protocol.Geo;
import io.sentry.protocol.SdkVersion;
import io.sentry.protocol.SentryId;
import io.sentry.protocol.User;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Describes user-mode sessions as application metrics.
 *
 * <p>A new session is a {@link #STARTED} counter. A session in a terminal state is an {@link
 * #ENDED} counter with its status, plus a {@link #DURATION} distribution if it exited normally.
 *
 * <p>Release, environment and distinct id come from the session, not from the options, because a
 * session from a previous run can belong to an older release.
 */
@ApiStatus.Internal
public final class SessionMetrics {

  /** Value of the {@code sentry.origin} attribute on every session metric. */
  public static final @NotNull String ORIGIN = "auto.session";

  public static final @NotNull String ATTRIBUTE_ORIGIN = "sentry.origin";
  public static final @NotNull String ATTRIBUTE_COUNTRY_CODE = "geo.country_code";

  static final @NotNull String STARTED = "session.started";
  static final @NotNull String ENDED = "session.ended";
  static final @NotNull String DURATION = "session.duration";

  private SessionMetrics() {}

  static boolean isEnabled(final @NotNull SentryOptions options) {
    return options.getMetrics().isEnabled() && options.getMetrics().isEnableSessionTracking();
  }

  /**
   * Creates the envelope item with the metrics of a session update, to send next to that update.
   *
   * @return the item, or null if session metrics are disabled or the update has no metrics
   */
  public static @Nullable SentryEnvelopeItem createEnvelopeItem(
      final @NotNull IScopes scopes,
      final @NotNull SentryOptions options,
      final @NotNull Session session) {
    if (!isEnabled(options)) {
      return null;
    }
    final @NotNull IScope scope =
        new CombinedScopeView(
            scopes.getGlobalScope(), scopes.getIsolationScope(), scopes.getScope());
    return scope.getClient().createSessionMetricsItem(session, scope);
  }

  @SuppressWarnings("JavaUtilDate")
  static @NotNull List<SentryMetricsEvent> fromSession(
      final @NotNull Session session,
      final @NotNull IScope scope,
      final @NotNull SentryOptions options) {
    final @NotNull List<SentryMetricsEvent> metrics = new ArrayList<>(2);
    if (session.isTerminated()) {
      final @Nullable Date ended = session.getTimestamp();
      if (ended == null) {
        return metrics;
      }
      metrics.add(createEnded(ENDED, "counter", 1.0, ended, session, scope, options));

      final @Nullable Double duration = session.getDuration();
      // Only the duration of a clean exit is meaningful, see
      // https://develop.sentry.dev/sdk/telemetry/sessions/#terminal-session-states
      if (session.getStatus() == Session.State.Exited && duration != null) {
        final @NotNull SentryMetricsEvent metric =
            createEnded(DURATION, "distribution", duration, ended, session, scope, options);
        metric.setUnit(MetricsUnit.Duration.SECOND);
        metrics.add(metric);
      }
      return metrics;
    }

    final @Nullable Date started = session.getStarted();
    if (Boolean.TRUE.equals(session.getInit()) && started != null) {
      metrics.add(create(STARTED, "counter", 1.0, started, session, scope, options));
    }
    return metrics;
  }

  private static @NotNull SentryMetricsEvent createEnded(
      final @NotNull String name,
      final @NotNull String type,
      final double value,
      final @NotNull Date timestamp,
      final @NotNull Session session,
      final @NotNull IScope scope,
      final @NotNull SentryOptions options) {
    final @NotNull SentryMetricsEvent metric =
        create(name, type, value, timestamp, session, scope, options);
    setString(metric, "session.status", session.getStatus().name().toLowerCase(Locale.ROOT));
    metric.setAttribute(
        "session.errors",
        new SentryLogEventAttributeValue(SentryAttributeType.INTEGER, session.errorCount()));
    setString(metric, "session.abnormal_mechanism", session.getAbnormalMechanism());
    return metric;
  }

  private static @NotNull SentryMetricsEvent create(
      final @NotNull String name,
      final @NotNull String type,
      final double value,
      final @NotNull Date timestamp,
      final @NotNull Session session,
      final @NotNull IScope scope,
      final @NotNull SentryOptions options) {
    final @Nullable ISpan span = scope.getSpan();
    final @NotNull SentryId traceId =
        span == null
            ? scope.getPropagationContext().getTraceId()
            : span.getSpanContext().getTraceId();
    final @NotNull SentryMetricsEvent metric =
        new SentryMetricsEvent(traceId, DateUtils.dateToSeconds(timestamp), name, type, value);

    for (final @NotNull SentryAttribute attribute : scope.getAttributes().values()) {
      metric.setAttribute(
          attribute.getName(), SentryLogEventAttributeValue.fromAttribute(attribute));
    }

    setString(metric, ATTRIBUTE_ORIGIN, ORIGIN);
    setString(metric, "sentry.release", session.getRelease());
    setString(metric, "sentry.environment", session.getEnvironment());
    setString(metric, "session.id", session.getSessionId());
    setString(metric, "user.id", session.getDistinctId());

    final @Nullable SdkVersion sdkVersion = options.getSdkVersion();
    if (sdkVersion != null) {
      setString(metric, "sentry.sdk.name", sdkVersion.getName());
      setString(metric, "sentry.sdk.version", sdkVersion.getVersion());
    }

    final @Nullable User user = scope.getUser();
    final @Nullable Geo geo = user == null ? null : user.getGeo();
    if (geo != null) {
      setString(metric, ATTRIBUTE_COUNTRY_CODE, geo.getCountryCode());
    }
    return metric;
  }

  private static void setString(
      final @NotNull SentryMetricsEvent metric,
      final @NotNull String key,
      final @Nullable String value) {
    if (value != null) {
      metric.setAttribute(key, new SentryLogEventAttributeValue(SentryAttributeType.STRING, value));
    }
  }
}
