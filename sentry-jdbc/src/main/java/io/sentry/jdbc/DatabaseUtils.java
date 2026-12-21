package io.sentry.jdbc;

import com.p6spy.engine.common.ConnectionInformation;
import com.p6spy.engine.common.StatementInformation;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Reads the database system and name from a JDBC connection URL.
 *
 * <p>Runs once per span, so it works on indexes into the URL rather than copies of it: only the
 * database system and name are extracted, both lowercased.
 */
@ApiStatus.Internal
public final class DatabaseUtils {

  private static final @NotNull DatabaseDetails EMPTY = new DatabaseDetails(null, null);

  /** Systems with special handling below, returned as these literals without a copy. */
  private static final @NotNull String[] KNOWN_SYSTEMS = {
    "hsqldb",
    "h2",
    "derby",
    "sqlite",
    "mariadb",
    "mysql",
    "postgresql",
    "mongo",
    "sqlserver",
    "oracle",
    "datadirect",
    "tibcosoftware",
    "jtds",
    "microsoft"
  };

  /** ASCII characters {@link #isPlainUriTail} accepts. */
  private static final boolean[] PLAIN_URI_CHARS = new boolean[128];

  static {
    for (char c = 'a'; c <= 'z'; c++) {
      PLAIN_URI_CHARS[c] = true;
      PLAIN_URI_CHARS[c - 'a' + 'A'] = true;
    }
    for (char c = '0'; c <= '9'; c++) {
      PLAIN_URI_CHARS[c] = true;
    }
    for (final char c : "-_.!~*'()$,;:@&=+/?".toCharArray()) {
      PLAIN_URI_CHARS[c] = true;
    }
  }

  private static final @NotNull String SQLSERVER_DATABASE_NAME = ";databasename=";
  private static final @NotNull String ORACLE_THIN_URI = "oracle:thin:@//";
  private static final @NotNull String ORACLE_THIN_TNS = "oracle:thin:@(";
  private static final @NotNull String ORACLE_SERVICE_NAME = "(service_name=";

  public static DatabaseDetails readFrom(
      final @Nullable StatementInformation statementInformation) {
    if (statementInformation == null) {
      return EMPTY;
    }

    final @Nullable ConnectionInformation connectionInformation =
        statementInformation.getConnectionInformation();
    return readFrom(connectionInformation);
  }

  public static DatabaseDetails readFrom(
      final @Nullable ConnectionInformation connectionInformation) {
    if (connectionInformation == null) {
      return EMPTY;
    }

    return parse(connectionInformation.getUrl());
  }

  public static DatabaseDetails parse(final @Nullable String databaseConnectionUrl) {
    if (databaseConnectionUrl == null) {
      return EMPTY;
    }
    try {
      return parseUrl(databaseConnectionUrl);
    } catch (RuntimeException e) {
      // This runs in a p6spy callback on the thread executing the user's statement. A bug in this
      // parser must not fail that statement, so any RuntimeException gives no details: the span
      // then has no db.system or db.name, and its query is sanitized in the conservative dialect.
      // Errors are not caught. The URL is never logged: it may contain credentials.
      return EMPTY;
    }
  }

  /**
   * Skips a {@code jdbc:} and a {@code p6spy:} prefix, then a driver prefix such as {@code jtds:}
   * for as long as one follows.
   */
  private static @NotNull DatabaseDetails parseUrl(final @NotNull String url) {
    int from = 0;
    while (true) {
      int start = skipPrefix(url, from, "jdbc:");
      start = skipPrefix(url, start, "p6spy:");
      final int systemEnd = url.indexOf(':', start);
      if (systemEnd < 0) {
        return EMPTY;
      }
      final @NotNull String dbSystem = dbSystem(url, start, systemEnd);
      if (!isDriverPrefix(dbSystem)) {
        return parseDbSystemSpecific(url, dbSystem, start, systemEnd + 1);
      }
      from = systemEnd + 1;
    }
  }

  private static boolean isDriverPrefix(final @NotNull String dbSystem) {
    return "datadirect".equalsIgnoreCase(dbSystem)
        || "tibcosoftware".equalsIgnoreCase(dbSystem)
        || "jtds".equalsIgnoreCase(dbSystem)
        || "microsoft".equalsIgnoreCase(dbSystem);
  }

  /**
   * Compares with {@code equalsIgnoreCase}, which also folds non-ASCII letters ({@code ſqlite} is
   * SQLite), as this parser always has. For a known system it returns on the identity check.
   *
   * @param start where the database system starts
   * @param afterSystem the index after the colon that ends the database system
   */
  private static @NotNull DatabaseDetails parseDbSystemSpecific(
      final @NotNull String url,
      final @NotNull String dbSystem,
      final int start,
      final int afterSystem) {
    if ("hsqldb".equalsIgnoreCase(dbSystem)
        || "h2".equalsIgnoreCase(dbSystem)
        || "derby".equalsIgnoreCase(dbSystem)
        || "sqlite".equalsIgnoreCase(dbSystem)) {
      if (url.indexOf("//", start) >= 0) {
        return new DatabaseDetails(dbSystem, uriDbName(url, afterSystem));
      }
      return new DatabaseDetails(dbSystem, fileDbName(url, afterSystem));
    }
    if ("mariadb".equalsIgnoreCase(dbSystem)
        || "mysql".equalsIgnoreCase(dbSystem)
        || "postgresql".equalsIgnoreCase(dbSystem)
        || "mongo".equalsIgnoreCase(dbSystem)) {
      // Read after the system, so a sub-protocol (mysql:loadbalance://host/db) is the URI's scheme.
      // Without an authority the tail may be key-value properties (Password=...;Server=...), so
      // it is no name, except for PostgreSQL's short form (postgresql:db).
      if (authorityStart(url, afterSystem) >= 0) {
        return new DatabaseDetails(dbSystem, uriDbName(url, afterSystem));
      }
      if ("postgresql".equalsIgnoreCase(dbSystem)) {
        return new DatabaseDetails(dbSystem, shortFormDbName(url, afterSystem));
      }
      return new DatabaseDetails(dbSystem, null);
    }
    if ("sqlserver".equalsIgnoreCase(dbSystem)) {
      final int index = indexOfIgnoreCase(url, SQLSERVER_DATABASE_NAME, start);
      if (index >= 0) {
        final int nameStart = index + SQLSERVER_DATABASE_NAME.length();
        return new DatabaseDetails(
            dbSystem, lowercase(url, nameStart, indexOf(url, ';', nameStart)));
      }
    }
    if ("oracle".equalsIgnoreCase(dbSystem)) {
      final int indexOfUri = indexOfIgnoreCase(url, ORACLE_THIN_URI, start);
      if (indexOfUri >= 0) {
        final int authorityStart = indexOfUri + ORACLE_THIN_URI.length();
        final @Nullable String dbName =
            isPlainUriTail(url, authorityStart)
                ? plainUriDbName(url, authorityStart)
                : uriDbNameFromUri("makethisaprotocol://" + url.substring(authorityStart));
        return new DatabaseDetails(dbSystem, dbName);
      }

      if (indexOfIgnoreCase(url, ORACLE_THIN_TNS, start) >= 0) {
        final int indexOfServiceName = indexOfIgnoreCase(url, ORACLE_SERVICE_NAME, start);
        if (indexOfServiceName >= 0) {
          final int serviceNameStart = indexOfServiceName + ORACLE_SERVICE_NAME.length();
          final int serviceNameEnd = url.indexOf(')', serviceNameStart);
          if (serviceNameEnd < 0) {
            return EMPTY;
          }
          return new DatabaseDetails(dbSystem, lowercase(url, serviceNameStart, serviceNameEnd));
        }
      }
    }

    return new DatabaseDetails(dbSystem, null);
  }

  /** The lowercased database system, a literal for known systems. */
  private static @NotNull String dbSystem(
      final @NotNull String url, final int start, final int end) {
    final int length = end - start;
    for (final @NotNull String known : KNOWN_SYSTEMS) {
      if (known.length() == length && startsWithIgnoreCase(url, start, known)) {
        return known;
      }
    }
    return lowercase(url, start, end);
  }

  /**
   * The name of a file or in-memory database: the third {@code :}-separated part of the URL (the
   * path after it if that part is a Windows drive), or the second if there is no third, cut at the
   * connection properties: {@code ;} (H2, HSQLDB, Derby) and {@code ?} or {@code #} (SQLite and
   * HSQLDB URIs). The properties can hold a database key or password, also with a {@code :} in it,
   * so the parts are only looked for before them.
   */
  private static @Nullable String fileDbName(final @NotNull String url, final int afterSystem) {
    int propertiesStart = afterSystem;
    while (propertiesStart < url.length()) {
      final char c = url.charAt(propertiesStart);
      if (c == ';' || c == '?' || c == '#') {
        break;
      }
      propertiesStart++;
    }
    final int secondColon = url.indexOf(':', afterSystem);
    final boolean hasSecondPart = secondColon >= 0 && secondColon < propertiesStart;
    int partStart = hasSecondPart ? secondColon + 1 : afterSystem;
    // A Windows drive after a prefix (file:C:/data, or file:/C:/data as File.toURI() writes it) is
    // not the name: the path after it is, as for a URL without the prefix (C:/data).
    if (hasSecondPart) {
      final int driveStart =
          partStart < url.length() && url.charAt(partStart) == '/' ? partStart + 1 : partStart;
      if (isWindowsDrive(url, driveStart)) {
        partStart = driveStart + 2;
      }
    }
    final int partEnd =
        hasSecondPart ? Math.min(indexOf(url, ':', partStart), propertiesStart) : propertiesStart;
    return partEnd == partStart ? null : lowercase(url, partStart, partEnd);
  }

  /**
   * The name of PostgreSQL's short form without host ({@code postgresql:db}): the part of {@code
   * url} from {@code from} up to a {@code ?} or {@code #}, lowercased, if it is a plain name of
   * ASCII letters, digits, {@code _}, {@code .}, {@code $} and {@code -}; otherwise {@code null}.
   * An allowlist, so that a tail of any other shape, such as connection properties with a password,
   * gives no name.
   */
  private static @Nullable String shortFormDbName(final @NotNull String url, final int from) {
    int end = from;
    while (end < url.length()) {
      final char c = url.charAt(end);
      if (c == '?' || c == '#') {
        break;
      }
      if (!isAsciiLetter(c) && !isAsciiDigit(c) && c != '_' && c != '.' && c != '$' && c != '-') {
        return null;
      }
      end++;
    }
    return end == from ? null : lowercase(url, from, end);
  }

  /**
   * The database name of {@code url.substring(uriStart)} read as a URI: the path without its
   * leading {@code /}, cut at {@code ;}, or {@code null} if empty. {@link URI} is only used when
   * the plain scan below could disagree with it.
   */
  private static @Nullable String uriDbName(final @NotNull String url, final int uriStart) {
    final int authorityStart = authorityStart(url, uriStart);
    if (authorityStart >= 0 && isPlainUriTail(url, authorityStart)) {
      return plainUriDbName(url, authorityStart);
    }
    return uriDbNameFromUri(url.substring(uriStart));
  }

  /**
   * The index after {@code //} if {@code url.substring(uriStart)} is {@code //authority...} or
   * {@code scheme://authority...}, otherwise -1.
   */
  private static int authorityStart(final @NotNull String url, final int uriStart) {
    if (url.startsWith("//", uriStart)) {
      return uriStart + 2;
    }
    final int length = url.length();
    if (uriStart >= length || !isAsciiLetter(url.charAt(uriStart))) {
      return -1;
    }
    int i = uriStart + 1;
    while (i < length && isSchemeChar(url.charAt(i))) {
      i++;
    }
    return url.startsWith("://", i) ? i + 3 : -1;
  }

  /**
   * Whether every character from {@code from} on is one that {@link URI} accepts in any component
   * and never decodes. No {@code %} (decoded by {@link URI#getPath()}), no {@code #}, {@code [} or
   * {@code ]} (fragment, IPv6), no space or other character {@link URI} rejects, and no non-ASCII.
   * For such input {@link #plainUriDbName} gives the name {@link URI} would. {@link URI} fails only
   * on an empty authority with nothing after it ({@code mysql://}), where both give {@code null}.
   */
  private static boolean isPlainUriTail(final @NotNull String url, final int from) {
    for (int i = from; i < url.length(); i++) {
      final char c = url.charAt(i);
      if (c >= PLAIN_URI_CHARS.length || !PLAIN_URI_CHARS[c]) {
        return false;
      }
    }
    return true;
  }

  /**
   * The database name of a URI whose authority starts at {@code authorityStart}, for input that
   * passed {@link #isPlainUriTail}: the authority ends at {@code /} or {@code ?}, the path at
   * {@code ?}.
   */
  private static @Nullable String plainUriDbName(
      final @NotNull String url, final int authorityStart) {
    final int length = url.length();
    int pathStart = authorityStart;
    while (pathStart < length && url.charAt(pathStart) != '/' && url.charAt(pathStart) != '?') {
      pathStart++;
    }
    if (pathStart == length || url.charAt(pathStart) == '?') {
      return null;
    }
    final int nameStart = pathStart + 1;
    int nameEnd = nameStart;
    while (nameEnd < length && url.charAt(nameEnd) != '?' && url.charAt(nameEnd) != ';') {
      nameEnd++;
    }
    return nameEnd == nameStart ? null : lowercase(url, nameStart, nameEnd);
  }

  private static @Nullable String uriDbNameFromUri(final @NotNull String uriString) {
    try {
      final @Nullable String path = new URI(uriString.toLowerCase(Locale.ROOT)).getPath();
      if (path == null) {
        return null;
      }
      final int nameStart = path.startsWith("/") ? 1 : 0;
      final int nameEnd = indexOf(path, ';', nameStart);
      return nameEnd == nameStart ? null : path.substring(nameStart, nameEnd);
    } catch (URISyntaxException e) {
      return null;
    }
  }

  private static int skipPrefix(
      final @NotNull String url, final int from, final @NotNull String prefix) {
    return startsWithIgnoreCase(url, from, prefix) ? from + prefix.length() : from;
  }

  /** Index of the lowercase ASCII {@code needle} in {@code url}, ignoring case, or -1. */
  private static int indexOfIgnoreCase(
      final @NotNull String url, final @NotNull String needle, final int from) {
    final char first = needle.charAt(0);
    final char firstUpper = first >= 'a' && first <= 'z' ? (char) (first - ('a' - 'A')) : first;
    final int last = url.length() - needle.length();
    // Candidates are found with String.indexOf rather than by comparing at every index.
    int lower = url.indexOf(first, from);
    int upper = firstUpper != first ? url.indexOf(firstUpper, from) : -1;
    while (true) {
      final boolean lowerFirst = lower >= 0 && (upper < 0 || lower < upper);
      final int candidate = lowerFirst ? lower : upper;
      if (candidate < 0 || candidate > last) {
        return -1;
      }
      if (startsWithIgnoreCase(url, candidate, needle)) {
        return candidate;
      }
      if (lowerFirst) {
        lower = url.indexOf(first, candidate + 1);
      } else {
        upper = url.indexOf(firstUpper, candidate + 1);
      }
    }
  }

  /**
   * Whether {@code url} has the lowercase ASCII {@code needle} at {@code from}, folding only ASCII
   * letters. Unlike {@link String#regionMatches(boolean, int, String, int, int)}, which also folds
   * e.g. {@code ſ} to {@code s}, this matches what lowercasing the URL with {@link Locale#ROOT} and
   * comparing would, for needles without {@code k} (the Kelvin sign lowercases to {@code k}).
   */
  private static boolean startsWithIgnoreCase(
      final @NotNull String url, final int from, final @NotNull String needle) {
    if (from + needle.length() > url.length()) {
      return false;
    }
    for (int i = 0; i < needle.length(); i++) {
      char c = url.charAt(from + i);
      if (c >= 'A' && c <= 'Z') {
        c = (char) (c + ('a' - 'A'));
      }
      if (c != needle.charAt(i)) {
        return false;
      }
    }
    return true;
  }

  /** Index of {@code c} from {@code from}, or the length of {@code string} if absent. */
  private static int indexOf(final @NotNull String string, final char c, final int from) {
    final int index = string.indexOf(c, from);
    return index >= 0 ? index : string.length();
  }

  private static @NotNull String lowercase(
      final @NotNull String url, final int start, final int end) {
    return url.substring(start, end).toLowerCase(Locale.ROOT);
  }

  /** Whether {@code url} has a drive such as {@code C:/} or {@code C:\} at {@code from}. */
  private static boolean isWindowsDrive(final @NotNull String url, final int from) {
    if (from + 2 >= url.length()) {
      return false;
    }
    final char separator = url.charAt(from + 2);
    return isAsciiLetter(url.charAt(from))
        && url.charAt(from + 1) == ':'
        && (separator == '/' || separator == '\\');
  }

  private static boolean isAsciiLetter(final char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean isAsciiDigit(final char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isSchemeChar(final char c) {
    return isAsciiLetter(c) || isAsciiDigit(c) || c == '+' || c == '-' || c == '.';
  }

  public static final class DatabaseDetails {
    private final @Nullable String dbSystem;
    private final @Nullable String dbName;

    DatabaseDetails(final @Nullable String dbSystem, final @Nullable String dbName) {
      this.dbSystem = dbSystem;
      this.dbName = dbName;
    }

    public @Nullable String getDbSystem() {
      return dbSystem;
    }

    public @Nullable String getDbName() {
      return dbName;
    }
  }
}
