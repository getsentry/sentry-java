package io.sentry.util;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Checks if an URL matches the list of origins. */
@ApiStatus.Internal
public final class PropagationTargetsUtils {

  // Bounded cache of compiled origin regexes to avoid Pattern.compile() on every HTTP request.
  private static final int MAX_CACHED_PATTERNS = 256;
  private static final Object INVALID_PATTERN = new Object();
  private static final ConcurrentHashMap<String, Object> PATTERN_CACHE = new ConcurrentHashMap<>();

  public static boolean contain(final @NotNull List<String> origins, final @NotNull String url) {
    if (origins.isEmpty()) {
      return false;
    }
    for (final String origin : origins) {
      if (".*".equals(origin) && url.indexOf('\n') < 0 && url.indexOf('\r') < 0) {
        return true;
      }
      if (url.contains(origin)) {
        return true;
      }
      final @Nullable Pattern pattern = getCompiledPattern(origin);
      if (pattern != null && pattern.matcher(url).matches()) {
        return true;
      }
    }
    return false;
  }

  private static @Nullable Pattern getCompiledPattern(final @NotNull String regex) {
    final @Nullable Object cached = PATTERN_CACHE.get(regex);
    if (cached != null) {
      return cached instanceof Pattern ? (Pattern) cached : null;
    }
    try {
      final Pattern compiled = Pattern.compile(regex);
      if (PATTERN_CACHE.size() < MAX_CACHED_PATTERNS) {
        PATTERN_CACHE.putIfAbsent(regex, compiled);
      }
      return compiled;
    } catch (PatternSyntaxException e) {
      if (PATTERN_CACHE.size() < MAX_CACHED_PATTERNS) {
        PATTERN_CACHE.putIfAbsent(regex, INVALID_PATTERN);
      }
      return null;
    }
  }

  public static boolean contain(final @NotNull List<String> origins, final URI uri) {
    return contain(origins, uri.toString());
  }
}
