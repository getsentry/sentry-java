package io.sentry.jdbc;

import com.p6spy.engine.common.ConnectionInformation;
import com.p6spy.engine.common.StatementInformation;
import io.sentry.util.StringUtils;
import java.net.URI;
import java.util.Locale;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class DatabaseUtils {

  private static final @NotNull DatabaseDetails EMPTY = new DatabaseDetails(null, null);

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
      final @NotNull String rawUrl =
          removeP6SpyPrefix(databaseConnectionUrl.toLowerCase(Locale.ROOT));
      final int systemEnd = rawUrl.indexOf(':');
      if (systemEnd >= 0) {
        final @NotNull String dbSystem = rawUrl.substring(0, systemEnd);
        return parseDbSystemSpecific(dbSystem, rawUrl);
      }
    } catch (Throwable t) {
      // ignore
    }

    return EMPTY;
  }

  private static @NotNull DatabaseDetails parseDbSystemSpecific(
      final @NotNull String dbSystem, final @NotNull String urlString) {
    if ("hsqldb".equalsIgnoreCase(dbSystem)
        || "h2".equalsIgnoreCase(dbSystem)
        || "derby".equalsIgnoreCase(dbSystem)
        || "sqlite".equalsIgnoreCase(dbSystem)) {
      if (urlString.contains("//")) {
        return parseAsUri(dbSystem, StringUtils.removePrefix(urlString, dbSystem + ":"));
      }
      return new DatabaseDetails(dbSystem, fileDbName(urlString.substring(dbSystem.length() + 1)));
    }
    if ("mariadb".equalsIgnoreCase(dbSystem)
        || "mysql".equalsIgnoreCase(dbSystem)
        || "postgresql".equalsIgnoreCase(dbSystem)
        || "mongo".equalsIgnoreCase(dbSystem)) {
      return parseAsUri(dbSystem, urlString);
    }
    if ("sqlserver".equalsIgnoreCase(dbSystem)) {
      String dbProperty = ";databasename=";
      final int index = urlString.indexOf(dbProperty);
      if (index >= 0) {
        final @NotNull String dbNameAndMaybeMore = urlString.substring(index + dbProperty.length());
        return new DatabaseDetails(dbSystem, StringUtils.substringBefore(dbNameAndMaybeMore, ";"));
      }
    }
    if ("oracle".equalsIgnoreCase(dbSystem)) {
      String uriPrefix = "oracle:thin:@//";
      final int indexOfUri = urlString.indexOf(uriPrefix);
      if (indexOfUri >= 0) {
        final @NotNull String uri =
            "makethisaprotocol://" + urlString.substring(indexOfUri + uriPrefix.length());
        return parseAsUri(dbSystem, uri);
      }

      final int indexOfTnsNames = urlString.indexOf("oracle:thin:@(");
      if (indexOfTnsNames >= 0) {
        String serviceNamePrefix = "(service_name=";
        final int indexOfServiceName = urlString.indexOf(serviceNamePrefix);
        if (indexOfServiceName >= 0) {
          final int indexOfClosingBrace = urlString.indexOf(")", indexOfServiceName);
          final @NotNull String serviceName =
              urlString.substring(
                  indexOfServiceName + serviceNamePrefix.length(), indexOfClosingBrace);
          return new DatabaseDetails(dbSystem, serviceName);
        }
      }
    }
    if ("datadirect".equalsIgnoreCase(dbSystem)
        || "tibcosoftware".equalsIgnoreCase(dbSystem)
        || "jtds".equalsIgnoreCase(dbSystem)
        || "microsoft".equalsIgnoreCase(dbSystem)) {
      return parse(StringUtils.removePrefix(urlString, dbSystem + ":"));
    }

    return new DatabaseDetails(dbSystem, null);
  }

  private static final char[] FILE_DB_NAME_PROPERTY_SEPARATORS = {';', '?', '#'};

  /**
   * The name of a file or in-memory database: the second {@code :}-separated part of {@code
   * location}, or the first if there is no second, after cutting off the connection properties:
   * {@code ;} (H2, HSQLDB, Derby) and {@code ?} or {@code #} (SQLite and HSQLDB URIs). The
   * properties can hold a database key or password, also with a {@code :} in it, so they are cut
   * off before the split.
   *
   * @param location the URL after the database system and its {@code :}
   */
  private static @Nullable String fileDbName(final @NotNull String location) {
    int end = location.length();
    for (final char separator : FILE_DB_NAME_PROPERTY_SEPARATORS) {
      final int index = location.indexOf(separator);
      if (index >= 0 && index < end) {
        end = index;
      }
    }
    final @NotNull String[] parts = location.substring(0, end).split(":", -1);
    final @NotNull String name = parts.length > 1 ? parts[1] : parts[0];
    return name.isEmpty() ? null : name;
  }

  private static @NotNull DatabaseDetails parseAsUri(
      final @NotNull String dbSystem, final @NotNull String urlString) {
    try {
      final @NotNull URI url = new URI(urlString);
      String path = StringUtils.removePrefix(url.getPath(), "/");
      String pathWithoutProperties = StringUtils.substringBefore(path, ";");
      return new DatabaseDetails(
          dbSystem, pathWithoutProperties.isEmpty() ? null : pathWithoutProperties);
    } catch (Throwable t) {
      // ignore
    }
    return new DatabaseDetails(dbSystem, null);
  }

  private static @NotNull String removeP6SpyPrefix(final @NotNull String url) {
    return StringUtils.removePrefix(StringUtils.removePrefix(url, "jdbc:"), "p6spy:");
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
