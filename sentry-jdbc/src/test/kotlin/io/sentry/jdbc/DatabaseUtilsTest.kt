package io.sentry.jdbc

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DatabaseUtilsTest {
  @Test
  fun `parses to empty details for null`() {
    val details = DatabaseUtils.parse(null)
    assertNotNull(details)
    assertNull(details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for hsql in-memory`() {
    val details = DatabaseUtils.parse("jdbc:p6spy:hsqldb:mem:testdb;a=b")
    assertEquals("hsqldb", details.dbSystem)
    assertEquals("testdb", details.dbName)
  }

  @Test
  fun `detects db system for hsql in-memory legacy`() {
    val details = DatabaseUtils.parse("jdbc:p6spy:hsqldb:.;a=b")
    assertEquals("hsqldb", details.dbSystem)
    assertEquals(".", details.dbName)
  }

  @Test
  fun `detects db system for hsql remote`() {
    val details = DatabaseUtils.parse("jdbc:hsqldb:hsql://some-host.com:1234/testdb;a=b")
    assertEquals("hsqldb", details.dbSystem)
    assertEquals("testdb", details.dbName)
  }

  @Test
  fun `detects db system for h2 in-memory`() {
    val details = DatabaseUtils.parse("jdbc:h2:mem:AZ;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE")
    assertEquals("h2", details.dbSystem)
    assertEquals("az", details.dbName)
  }

  @Test
  fun `detects db system for h2 tcp`() {
    val details = DatabaseUtils.parse("jdbc:h2:tcp://localhost/~/test")
    assertEquals("h2", details.dbSystem)
    assertEquals("~/test", details.dbName)
  }

  @Test
  fun `detects db system for derby`() {
    val details = DatabaseUtils.parse("jdbc:derby:sample")
    assertEquals("derby", details.dbSystem)
    assertEquals("sample", details.dbName)
  }

  @Test
  fun `detects db system for derby remote`() {
    val details = DatabaseUtils.parse("jdbc:derby://some-host.com:1234/sample")
    assertEquals("derby", details.dbSystem)
    assertEquals("sample", details.dbName)
  }

  @Test
  fun `detects db system for derby remote no port`() {
    val details = DatabaseUtils.parse("jdbc:derby://some-host.com/sample")
    assertEquals("derby", details.dbSystem)
    assertEquals("sample", details.dbName)
  }

  @Test
  fun `detects db system for sqlite`() {
    val details = DatabaseUtils.parse("jdbc:sqlite:sample.db")
    assertEquals("sqlite", details.dbSystem)
    assertEquals("sample.db", details.dbName)
  }

  @Test
  fun `detects db system for sqlite memory`() {
    val details = DatabaseUtils.parse("jdbc:sqlite::memory:")
    assertEquals("sqlite", details.dbSystem)
    assertEquals("memory", details.dbName)
  }

  @Test
  fun `detects db system for sqlite windows`() {
    val details = DatabaseUtils.parse("jdbc:sqlite:C:/sqlite/db/some.db")
    assertEquals("sqlite", details.dbSystem)
    assertEquals("/sqlite/db/some.db", details.dbName)
  }

  @Test
  fun `reads the path after a Windows drive, also behind a file prefix`() {
    // url to expected db.name; the drive is dropped, as it always was without a prefix
    val cases =
      listOf(
        "jdbc:h2:file:C:/data/sample" to "/data/sample",
        "jdbc:h2:file:C:/data/sample;AUTO_SERVER=TRUE" to "/data/sample",
        "jdbc:h2:C:/data/sample" to "/data/sample",
        "jdbc:hsqldb:file:D:\\db\\test" to "\\db\\test",
        "jdbc:sqlite:file:C:/db/app.db?key=secret" to "/db/app.db",
        "jdbc:derby:directory:C:/db/sample;create=true" to "/db/sample",
        // as java.io.File.toURI() writes it
        "jdbc:sqlite:file:/C:/db/app.db" to "/db/app.db",
        "jdbc:h2:file:/C:/data/sample;AUTO_SERVER=TRUE" to "/data/sample",
        // a one-letter name is not a drive
        "jdbc:h2:mem:c" to "c",
      )

    cases.forEach { (url, dbName) ->
      assertWithMessage(url).that(DatabaseUtils.parse(url).dbName).isEqualTo(dbName)
    }
  }

  @Test
  fun `detects db system for sqlite linux`() {
    val details = DatabaseUtils.parse("jdbc:sqlite:/home/sqlite/db/some.db")
    assertEquals("sqlite", details.dbSystem)
    assertEquals("/home/sqlite/db/some.db", details.dbName)
  }

  @Test
  fun `detects db system for mongo`() {
    val details = DatabaseUtils.parse("jdbc:mongo://some-server.com:1234/mydb")
    assertEquals("mongo", details.dbSystem)
    assertEquals("mydb", details.dbName)
  }

  @Test
  fun `detects db system for mongo no db`() {
    val details = DatabaseUtils.parse("jdbc:mongo://some-server.com:1234")
    assertEquals("mongo", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for postgres without database`() {
    val details = DatabaseUtils.parse("jdbc:postgresql://localhost:5432/")
    assertEquals("postgresql", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for redis`() {
    val details = DatabaseUtils.parse("jdbc:redis:Server=127.0.0.1;Port=6379;Password=myPassword;")
    assertEquals("redis", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for dynamodb`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:amazondynamodb:Access Key=xxx;Secret Key=xxx;Domain=amazonaws.com;Region=OREGON;",
      )
    assertEquals("amazondynamodb", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for oracle`() {
    val details = DatabaseUtils.parse("jdbc:oracle:thin:@//myoracle.db.server:1521/my_servicename")
    assertEquals("oracle", details.dbSystem)
    assertEquals("my_servicename", details.dbName)
  }

  @Test
  fun `detects db system for oracle2`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=myoracle.db.server)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=my_servicename)))",
      )
    assertEquals("oracle", details.dbSystem)
    assertEquals("my_servicename", details.dbName)
  }

  @Test
  fun `detects db system for mariadb`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:mariadb://example.skysql.net:5001/jdbc_demo?useSsl=true&serverSslCert=/path/to/skysql_chain.pem",
      )
    assertEquals("mariadb", details.dbSystem)
    assertEquals("jdbc_demo", details.dbName)
  }

  @Test
  fun `detects db system for mariadb no host and port`() {
    val details = DatabaseUtils.parse("jdbc:mariadb://")
    assertEquals("mariadb", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for mysql`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:mysql://mysql.db.server:3306/my_database?useSSL=false&serverTimezone=UTC",
      )
    assertEquals("mysql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for mysql no host and port and database`() {
    val details = DatabaseUtils.parse("jdbc:mysql://")
    assertEquals("mysql", details.dbSystem)
    assertNull(details.dbName)
  }

  @Test
  fun `detects db system for mssql`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:sqlserver://mssql.db.server\\\\mssql_instance;databaseName=my_database",
      )
    assertEquals("sqlserver", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for mssql2`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:sqlserver://mssql.db.server\\\\mssql_instance;databaseName=my_database;otherProperty=value",
      )
    assertEquals("sqlserver", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for mssql2 no host and port`() {
    val details =
      DatabaseUtils.parse("jdbc:sqlserver://;databaseName=my_database;otherProperty=value")
    assertEquals("sqlserver", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for postgres`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:postgresql://postgresql.db.server:5430/my_database?ssl=true&loglevel=2",
      )
    assertEquals("postgresql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for postgres no host and port`() {
    val details = DatabaseUtils.parse("jdbc:postgresql:///my_database?ssl=true&loglevel=2")
    assertEquals("postgresql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for datadirect postgres`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:datadirect:postgresql://postgresql.db.server:5430/my_database?ssl=true&loglevel=2",
      )
    assertEquals("postgresql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for tibcosoftware postgres`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:tibcosoftware:postgresql://postgresql.db.server:5430/my_database?ssl=true&loglevel=2",
      )
    assertEquals("postgresql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for jtds postgres`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:jtds:postgresql://postgresql.db.server:5430/my_database?ssl=true&loglevel=2",
      )
    assertEquals("postgresql", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `detects db system for microsoft sqlserver`() {
    val details =
      DatabaseUtils.parse(
        "jdbc:microsoft:sqlserver://mssql.db.server\\\\mssql_instance;databaseName=my_database",
      )
    assertEquals("sqlserver", details.dbSystem)
    assertEquals("my_database", details.dbName)
  }

  @Test
  fun `keeps connection properties out of file-based database names`() {
    // url to expected db.name; the properties may hold the database key or password
    val cases =
      listOf(
        "jdbc:sqlite:sample.db?journal_mode=WAL&password=secret" to "sample.db",
        "jdbc:sqlite:/data/app.db?key=secret" to "/data/app.db",
        "jdbc:sqlite:file:/data/app.db?key=secret#frag" to "/data/app.db",
        "jdbc:sqlite:file:/data/app.db#secret" to "/data/app.db",
        "jdbc:sqlite:file::memory:?cache=shared" to null,
        "jdbc:p6spy:sqlite:sample.db?password=secret" to "sample.db",
        "jdbc:hsqldb:file:db?password=secret" to "db",
        "jdbc:h2:file:/data/app?key=secret" to "/data/app",
        // a colon in the properties is not the separator of a third part
        "jdbc:sqlite:app.db?key=foo:secret" to "app.db",
        "jdbc:sqlite:app.db#foo:secret" to "app.db",
        "jdbc:h2:~/test;PASSWORD=my:secret" to "~/test",
        "jdbc:h2:mem:test;PASSWORD=my:secret" to "test",
      )

    cases.forEach { (url, dbName) ->
      assertWithMessage(url).that(DatabaseUtils.parse(url).dbName).isEqualTo(dbName)
    }
  }

  @Test
  fun `gives no name for a tail without authority that is not a plain name`() {
    // key-value URLs, as CData drivers use them, hold the password; the systems but PostgreSQL
    // have no short form without host
    val urls =
      listOf(
        "jdbc:mysql:Password=secret;User=admin;Server=db.example.com;Database=orders;",
        "jdbc:mariadb:Password=secret;Server=localhost;",
        "jdbc:mongo:Password=secret;Server=localhost;",
        "jdbc:postgresql:User=admin;Password=secret;Server=db.example.com;Database=orders;",
        "jdbc:postgresql:secret@host",
        "jdbc:mysql:secret",
      )

    urls.forEach { url -> assertWithMessage(url).that(DatabaseUtils.parse(url).dbName).isNull() }
  }

  @Test
  fun `keeps credentials and query parameters out of URI-style database names`() {
    // url to expected db.name
    val cases =
      listOf(
        "jdbc:postgresql://app:secret@db.example.com:5432/orders" to "orders",
        "jdbc:mysql://db.example.com?user=app&password=se/cret" to null,
        "jdbc:mysql://db.example.com/orders?password=se/cret" to "orders",
        "jdbc:oracle:thin:@//db.example.com:1521/svc?password=se/cret" to "svc",
        "jdbc:postgresql://db.example.com/orders#secret" to "orders",
        "jdbc:postgresql://db.example.com#secret/notadb" to null,
      )

    cases.forEach { (url, dbName) ->
      assertWithMessage(url).that(DatabaseUtils.parse(url).dbName).isEqualTo(dbName)
    }
  }

  @Test
  fun `matches prefixes and systems ignoring case and lowercases the result`() {
    // url to expected (db.system, db.name)
    val cases =
      listOf(
        "JDBC:P6SPY:PostgreSQL://Host/Orders" to ("postgresql" to "orders"),
        "JDBC:Oracle:THIN:@//Host:1521/ORCLPDB1" to ("oracle" to "orclpdb1"),
        "JDBC:SQLServer://host;DATABASENAME=Orders" to ("sqlserver" to "orders"),
        "jdbc:Redis:Server=127.0.0.1" to ("redis" to null),
      )

    cases.forEach { (url, expected) ->
      val details = DatabaseUtils.parse(url)
      assertWithMessage(url).that(details.dbSystem to details.dbName).isEqualTo(expected)
    }
  }

  @Test
  fun `decodes percent-encoded database names`() {
    // url to expected db.name
    val cases =
      listOf(
        "jdbc:postgresql://db.example.com/my%5Fdatabase" to "my_database",
        "jdbc:oracle:thin:@//db.example.com:1521/my%5Fservice" to "my_service",
      )

    cases.forEach { (url, dbName) ->
      assertWithMessage(url).that(DatabaseUtils.parse(url).dbName).isEqualTo(dbName)
    }
  }

  @Test
  fun `parses a URL with deeply nested driver prefixes`() {
    // Errors are not caught: deep recursion would throw StackOverflowError into the caller
    val url = "jdbc:" + "jtds:".repeat(100_000) + "postgresql://db.example.com/orders"

    val details = DatabaseUtils.parse(url)

    assertThat(details.dbSystem to details.dbName).isEqualTo("postgresql" to "orders")
  }

  @Test
  fun `reads the database name from common URL forms`() {
    // url to expected (db.system, db.name)
    val cases =
      listOf(
        "jdbc:postgresql://host1:5432,host2:5432/orders" to ("postgresql" to "orders"),
        "jdbc:sqlserver://host:1433;encrypt=true;databaseName=orders" to ("sqlserver" to "orders"),
        // a sub-protocol before the hosts
        "jdbc:mysql:loadbalance://h1,h2/orders" to ("mysql" to "orders"),
        "jdbc:mysql:replication://h1,h2/orders?user=app" to ("mysql" to "orders"),
        "jdbc:mariadb:sequential://h1,h2/orders" to ("mariadb" to "orders"),
        // PostgreSQL's short forms without host
        "jdbc:postgresql:orders" to ("postgresql" to "orders"),
        "jdbc:postgresql:orders?password=secret" to ("postgresql" to "orders"),
        "jdbc:postgresql:/" to ("postgresql" to null),
      )

    cases.forEach { (url, expected) ->
      val details = DatabaseUtils.parse(url)
      assertWithMessage(url).that(details.dbSystem to details.dbName).isEqualTo(expected)
    }
  }
}
