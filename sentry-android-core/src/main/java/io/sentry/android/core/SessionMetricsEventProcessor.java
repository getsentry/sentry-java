package io.sentry.android.core;

import android.content.Context;
import android.os.Build;
import android.telephony.TelephonyManager;
import io.sentry.Hint;
import io.sentry.SentryAttributeType;
import io.sentry.SentryLevel;
import io.sentry.SentryLogEventAttributeValue;
import io.sentry.SentryMetricsEvent;
import io.sentry.SessionMetrics;
import io.sentry.internal.eventprocessor.SentryEventProcessor;
import io.sentry.util.ExceptionUtils;
import java.util.Locale;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Adds the OS and the country of the device to session metrics. */
final class SessionMetricsEventProcessor implements SentryEventProcessor {

  private final @NotNull Context context;
  private final @NotNull SentryAndroidOptions options;

  SessionMetricsEventProcessor(
      final @NotNull Context context, final @NotNull SentryAndroidOptions options) {
    this.context = ContextUtils.getApplicationContext(context);
    this.options = options;
  }

  @Override
  public @NotNull SentryMetricsEvent process(
      final @NotNull SentryMetricsEvent event, final @NotNull Hint hint) {
    final @Nullable Map<String, SentryLogEventAttributeValue> attributes = event.getAttributes();
    if (attributes == null) {
      return event;
    }
    final @Nullable SentryLogEventAttributeValue origin =
        attributes.get(SessionMetrics.ATTRIBUTE_ORIGIN);
    if (origin == null || !SessionMetrics.ORIGIN.equals(origin.getValue())) {
      return event;
    }

    setString(event, "os", "Android " + Build.VERSION.RELEASE);

    // A country that the app set on the user wins over the one of the mobile network.
    if (options.getDataCollectionResolver().isUserInfo()
        && !attributes.containsKey(SessionMetrics.ATTRIBUTE_COUNTRY_CODE)) {
      final @Nullable String countryCode = getNetworkCountryCode();
      if (countryCode != null) {
        setString(event, SessionMetrics.ATTRIBUTE_COUNTRY_CODE, countryCode);
      }
    }
    return event;
  }

  private @Nullable String getNetworkCountryCode() {
    try {
      final @Nullable TelephonyManager telephonyManager =
          (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
      if (telephonyManager == null) {
        return null;
      }
      final @Nullable String countryCode = telephonyManager.getNetworkCountryIso();
      return countryCode == null || countryCode.isEmpty()
          ? null
          : countryCode.toUpperCase(Locale.ROOT);
    } catch (Throwable t) {
      // Broad because this calls into the telephony service, which throws different exceptions
      // across devices, e.g. without a mobile radio. The metric is then sent without a country.
      ExceptionUtils.rethrowIfFatal(t);
      options.getLogger().log(SentryLevel.WARNING, "Failed to read the network country.", t);
      return null;
    }
  }

  private static void setString(
      final @NotNull SentryMetricsEvent event,
      final @NotNull String key,
      final @NotNull String value) {
    event.setAttribute(key, new SentryLogEventAttributeValue(SentryAttributeType.STRING, value));
  }
}
