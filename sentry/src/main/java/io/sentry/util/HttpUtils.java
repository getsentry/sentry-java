package io.sentry.util;

import static io.sentry.util.UrlUtils.SENSITIVE_DATA_SUBSTITUTE;

import io.sentry.HttpStatusCodeRange;
import io.sentry.KeyValueCollectionBehavior;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class HttpUtils {

  // Keep these terms lowercase so sensitive-key checks only normalize the input key.
  private static final List<String> SENSITIVE_DATA_KEYS =
      Arrays.asList(
          "auth",
          "token",
          "secret",
          "password",
          "passwd",
          "pwd",
          "key",
          "jwt",
          "bearer",
          "sso",
          "saml",
          "csrf",
          "xsrf",
          "credentials",
          "session",
          "sid",
          "identity");

  private static final HttpStatusCodeRange CLIENT_ERROR_STATUS_CODES =
      new HttpStatusCodeRange(400, 499);

  private static final HttpStatusCodeRange SEVER_ERROR_STATUS_CODES =
      new HttpStatusCodeRange(500, 599);

  public static @Nullable String filterQueryParams(
      final @Nullable String query, final @NotNull KeyValueCollectionBehavior behavior) {
    if (query == null || behavior.getMode() == KeyValueCollectionBehavior.Mode.OFF) {
      return null;
    }
    return filterKeyValuePairs(query, behavior, false);
  }

  static @Nullable String filterFragment(
      final @Nullable String fragment, final @NotNull KeyValueCollectionBehavior behavior) {
    if (fragment == null || behavior.getMode() == KeyValueCollectionBehavior.Mode.OFF) {
      return null;
    }

    final int querySeparator = fragment.indexOf('?');
    if (querySeparator < 0) {
      return filterKeyValuePairs(fragment, behavior, true);
    }
    return fragment.substring(0, querySeparator + 1)
        + filterKeyValuePairs(fragment.substring(querySeparator + 1), behavior, true);
  }

  private static @NotNull String filterKeyValuePairs(
      final @NotNull String value,
      final @NotNull KeyValueCollectionBehavior behavior,
      final boolean preserveSegmentsWithoutSeparator) {
    final @NotNull StringBuilder filteredValue = new StringBuilder();
    final @NotNull String[] params = value.split("&", -1);
    for (int i = 0; i < params.length; i++) {
      if (i > 0) {
        filteredValue.append('&');
      }

      final @NotNull String param = params[i];
      final int separator = param.indexOf('=');
      if (separator < 0 && preserveSegmentsWithoutSeparator) {
        filteredValue.append(param);
        continue;
      }

      final @NotNull String name = separator < 0 ? param : param.substring(0, separator);
      final @NotNull String decodedName = decodeQueryParamName(name);
      final boolean sensitive = containsSensitiveDataKey(decodedName);
      final boolean matchesTerm = containsTerm(decodedName, behavior.getTerms());
      final boolean shouldFilter =
          sensitive
              || (behavior.getMode() == KeyValueCollectionBehavior.Mode.DENY_LIST && matchesTerm)
              || (behavior.getMode() == KeyValueCollectionBehavior.Mode.ALLOW_LIST && !matchesTerm);

      filteredValue.append(name);
      if (shouldFilter) {
        filteredValue.append('=').append(SENSITIVE_DATA_SUBSTITUTE);
      } else if (separator >= 0) {
        filteredValue.append(param.substring(separator));
      }
    }
    return filteredValue.toString();
  }

  public static @NotNull Map<String, String> filterHeaders(
      final @NotNull Map<String, String> headers,
      final @NotNull KeyValueCollectionBehavior behavior) {
    final @NotNull Map<String, String> filteredHeaders = new LinkedHashMap<>();
    if (behavior.getMode() == KeyValueCollectionBehavior.Mode.OFF) {
      return filteredHeaders;
    }

    for (final Map.Entry<String, String> header : headers.entrySet()) {
      final @NotNull String name = header.getKey();
      final boolean sensitive =
          containsSensitiveDataKey(name)
              || "Cookie".equalsIgnoreCase(name)
              || "Set-Cookie".equalsIgnoreCase(name);
      if (sensitive) {
        filteredHeaders.put(name, SENSITIVE_DATA_SUBSTITUTE);
      } else {
        final boolean matchesTerm = containsTerm(name, behavior.getTerms());
        final boolean shouldFilter =
            behavior.getMode() == KeyValueCollectionBehavior.Mode.DENY_LIST
                ? matchesTerm
                : !matchesTerm;
        filteredHeaders.put(name, shouldFilter ? SENSITIVE_DATA_SUBSTITUTE : header.getValue());
      }
    }
    return filteredHeaders;
  }

  // temp fix for JDK 21: The Charset overload requires Java 10.
  @SuppressWarnings("JdkObsolete")
  private static @NotNull String decodeQueryParamName(final @NotNull String name) {
    try {
      return URLDecoder.decode(name, "UTF-8");
    } catch (IllegalArgumentException | UnsupportedEncodingException ignored) {
      return name;
    }
  }

  /**
   * Returns whether {@code key} contains a term from the Data Collection spec's sensitive denylist,
   * matched partially and case-insensitively.
   */
  public static boolean containsSensitiveDataKey(final @NotNull String key) {
    final @NotNull String normalizedKey = key.toLowerCase(Locale.ROOT);
    for (final String term : SENSITIVE_DATA_KEYS) {
      if (normalizedKey.contains(term)) {
        return true;
      }
    }
    return false;
  }

  static boolean containsTerm(final @NotNull String key, final @NotNull List<String> terms) {
    final @NotNull String normalizedKey = key.toLowerCase(Locale.ROOT);
    for (final String term : terms) {
      if (term != null
          && !term.isEmpty()
          && normalizedKey.contains(term.toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  public static boolean isHttpClientError(final int statusCode) {
    return CLIENT_ERROR_STATUS_CODES.isInRange(statusCode);
  }

  public static boolean isHttpServerError(final int statusCode) {
    return SEVER_ERROR_STATUS_CODES.isInRange(statusCode);
  }
}
