package io.sentry

import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.lang.Exception
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.fail
import org.junit.Test

class JsonObjectDeserializerTest {
  private class Fixture {
    fun getSut(): JsonObjectDeserializer = JsonObjectDeserializer()
  }

  private val fixture = Fixture()

  @Test
  fun `deserialize null`() {
    val json = "null"
    val actual = deserialize(json)
    assertNull(actual)
  }

  @Test
  fun `deserialize string`() {
    val json = "\"String\""
    val actual = deserialize(json)
    assertEquals("String", actual)
  }

  @Test
  fun `deserialize int`() {
    val json = "1"
    val actual = deserialize(json)
    assertEquals(1, actual)
  }

  @Test
  fun `deserialize double`() {
    val json = "1.1"
    val actual = deserialize(json)
    assertEquals(1.1, actual)
  }

  @Test
  fun `deserialize negative int`() {
    assertEquals(-5, deserialize("-5"))
  }

  @Test
  fun `deserialize negative zero as int`() {
    val actual = deserialize("-0")

    assertThat(actual).isInstanceOf(Int::class.javaObjectType)
    assertThat(actual).isEqualTo(0)
  }

  @Test
  fun `deserialize negative double`() {
    assertEquals(-3.14, deserialize("-3.14"))
  }

  @Test
  fun `deserialize integral exponent notation as int`() {
    assertEquals(100, deserialize("1e2"))
    assertEquals(100, deserialize("1E2"))
  }

  @Test
  fun `deserialize fractional exponent notation as double`() {
    assertEquals(0.0025, deserialize("2.5e-3"))
  }

  @Test
  fun `deserialize whole-valued decimal as int`() {
    assertEquals(1, deserialize("1.0"))
  }

  @Test
  fun `deserialize max int as int`() {
    assertEquals(Int.MAX_VALUE, deserialize("2147483647"))
  }

  @Test
  fun `deserialize min int as int`() {
    val actual = deserialize("-2147483648")

    assertThat(actual).isInstanceOf(Int::class.javaObjectType)
    assertThat(actual).isEqualTo(Int.MIN_VALUE)
  }

  @Test
  fun `deserialize whole-valued decimal at int limits as int`() {
    val max = deserialize("2147483647.0")
    val min = deserialize("-2147483648.0")

    assertThat(max).isInstanceOf(Int::class.javaObjectType)
    assertThat(max).isEqualTo(Int.MAX_VALUE)
    assertThat(min).isInstanceOf(Int::class.javaObjectType)
    assertThat(min).isEqualTo(Int.MIN_VALUE)
  }

  @Test
  fun `deserialize integer just outside int range as long`() {
    assertThat(deserialize("2147483648")).isEqualTo(2147483648L)
    assertThat(deserialize("-2147483649")).isEqualTo(-2147483649L)
  }

  @Test
  fun `deserialize integer too large for a double to represent as exact long`() {
    assertThat(deserialize("9007199254740993")).isEqualTo(9007199254740993L)
    assertThat(deserialize("-1234567890123456789")).isEqualTo(-1234567890123456789L)
  }

  @Test
  fun `deserialize 18 and 19 digit integers as exact long`() {
    assertThat(deserialize("999999999999999999")).isEqualTo(999999999999999999L)
    assertThat(deserialize("-999999999999999999")).isEqualTo(-999999999999999999L)
    assertThat(deserialize("1000000000000000001")).isEqualTo(1000000000000000001L)
  }

  @Test
  fun `deserialize max and min long as long`() {
    assertThat(deserialize("9223372036854775807")).isEqualTo(Long.MAX_VALUE)
    assertThat(deserialize("-9223372036854775808")).isEqualTo(Long.MIN_VALUE)
  }

  @Test
  fun `deserialize integer just outside long range as exact big integer`() {
    assertThat(deserialize("9223372036854775808")).isEqualTo(BigInteger("9223372036854775808"))
    assertThat(deserialize("-9223372036854775809")).isEqualTo(BigInteger("-9223372036854775809"))
  }

  @Test
  fun `deserialize max unsigned long as exact big integer`() {
    assertThat(deserialize("18446744073709551615")).isEqualTo(BigInteger("18446744073709551615"))
  }

  @Test
  fun `deserialize whole-valued decimal just outside int range as double`() {
    assertThat(deserialize("2147483648.0")).isEqualTo(2147483648.0)
    assertThat(deserialize("-2147483649.0")).isEqualTo(-2147483649.0)
  }

  @Test
  fun `deserialize integral exponent notation outside int range as double`() {
    assertThat(deserialize("1e10")).isEqualTo(1.0e10)
    assertThat(deserialize("-1E10")).isEqualTo(-1.0e10)
  }

  @Test
  fun `deserialized integers are serialized with the same digits`() {
    val json =
      "[5,2147483648,9007199254740993,-1234567890123456789,18446744073709551615,-9223372036854775809]"
    val writer = StringWriter()

    JsonObjectWriter(writer, 100).value(NoOpLogger.getInstance(), deserialize(json))

    assertThat(writer.toString()).isEqualTo(json)
  }

  @Test
  fun `deserialize rejects literal overflowing to infinity`() {
    // Strict JSON forbids non-finite numbers, so an out-of-range literal must fail rather than be
    // stored as Infinity.
    assertFailsWith<IOException> { deserialize("1e400") }
  }

  @Test
  fun `deserialize rejects literal overflowing to negative infinity`() {
    assertFailsWith<IOException> { deserialize("-1e400") }
  }

  @Test
  fun `deserialize names the path of a number too large for a double`() {
    val inObject = assertFailsWith<IOException> { deserialize("""{"a":{"b":1e400}}""") }
    val inArray = assertFailsWith<IOException> { deserialize("""{"a":[1,1e400,2]}""") }

    assertThat(inObject)
      .hasMessageThat()
      .isEqualTo("Number is too large for a double: 1e400 at path $.a.b")
    assertThat(inArray)
      .hasMessageThat()
      .isEqualTo("Number is too large for a double: 1e400 at path $.a[1]")
  }

  @Test
  fun `deserialize 308 digit integer as exact big integer`() {
    val integer = "9".repeat(308)

    assertThat(deserialize(integer)).isEqualTo(BigInteger(integer))
    assertThat(deserialize("-$integer")).isEqualTo(BigInteger("-$integer"))
  }

  @Test
  fun `deserialize rejects integer too large for a double`() {
    val integer = "9".repeat(309)

    assertFailsWith<IOException> { deserialize(integer) }
    assertFailsWith<IOException> { deserialize("-$integer") }
  }

  @Test
  fun `deserialize keeps literal overflowing to infinity when reader is lenient`() {
    val reader = JsonObjectReader(StringReader("[1e400,-1e400]")).apply { setLenient(true) }

    assertThat(fixture.getSut().deserialize(reader))
      .isEqualTo(listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))
  }

  @Test
  fun `deserialize reads integer too large for a double as infinity when reader is lenient`() {
    val integer = "9".repeat(309)
    val reader = JsonObjectReader(StringReader("[$integer,-$integer]")).apply { setLenient(true) }

    assertThat(fixture.getSut().deserialize(reader))
      .isEqualTo(listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))
  }

  @Test
  fun `deserialize array`() {
    val json = "[\"a\",\"b\"]"
    val actual = deserialize(json)
    assertEquals(listOf("a", "b"), actual)
  }

  @Test
  fun `deserialize malformed fails`() {
    val json = "{\"fixture-key\": \"fixture-value\""
    try {
      deserialize(json)
      fail()
    } catch (e: Exception) {
      // Success
    }
  }

  @Test
  fun `deserialize json empty`() {
    val json = "{}"
    val actual = deserialize(json)

    assertEquals(emptyMap<String, Any>(), actual)
  }

  @Test
  fun `deserialize json null`() {
    val json = "{\"fixture-key\": null}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to null), actual)
  }

  @Test
  fun `deserialize json string`() {
    val json = "{\"fixture-key\": \"fixture-value\"}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to "fixture-value"), actual)
  }

  @Test
  fun `deserialize json object int`() {
    val json = "{\"fixture-key\": 123}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to 123), actual)
  }

  @Test
  fun `deserialize json object double`() {
    val json = "{\"fixture-key\": 123.321}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to 123.321), actual)
  }

  @Test
  fun `deserialize json object boolean`() {
    val json = "{\"fixture-key\": true}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to true), actual)
  }

  @Test
  fun `deserialize json object null array`() {
    val json = "{\"fixture-key\":[null,null]}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to listOf(null, null)), actual)
  }

  @Test
  fun `deserialize json object string array`() {
    val json = "{\"fixture-key\":[\"fixture-entry-1\",\"fixture-entry-2\"]}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to listOf("fixture-entry-1", "fixture-entry-2")), actual)
  }

  @Test
  fun `deserialize json object int array`() {
    val json = "{\"fixture-key\":[1,2]}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to listOf(1, 2)), actual)
  }

  @Test
  fun `deserialize json object double array`() {
    val json = "{\"fixture-key\":[1.1,2.2]}"
    val actual = deserialize(json)

    assertEquals(mapOf("fixture-key" to listOf(1.1, 2.2)), actual)
  }

  @Test
  fun `deserialize json object object array`() {
    val json = "{\"fixture-key\":[{\"id\":1},{\"id\":2}]}"
    val expected = mapOf("fixture-key" to listOf(mapOf("id" to 1), mapOf("id" to 2)))

    val actual = deserialize(json)
    assertEquals(expected, actual)
  }

  @Test
  fun `deserialize json object array array`() {
    val json = "{\"fixture-key\":[[\"a\"],[\"b\"]]}"
    val expected = mapOf("fixture-key" to listOf(listOf("a"), listOf("b")))

    val actual = deserialize(json)
    assertEquals(expected, actual)
  }

  @Test
  fun `deserialize json object object`() {
    val json =
      """
      {
          "key": {
              "key": "value"
          }
      }
      """
        .trimIndent()
    val expected = mapOf<String, Any>("key" to mapOf("key" to "value"))

    val actual = deserialize(json)
    assertEquals(expected, actual)
  }

  @Test
  fun `deserialize json object object with nesting`() {
    val json =
      """
      {
          "fixture-key":
          {
              "string": "fixture-string",
              "int": 123,
              "double": 123.321,
              "boolean": true,
              "array":
              [
                  "a",
                  "b",
                  "c"
              ],
              "object":
              {
                  "key": "value"
              }
          }
      }
      """
        .trimIndent()

    val expected =
      mapOf<String, Any>(
        "fixture-key" to
          mapOf(
            "string" to "fixture-string",
            "int" to 123,
            "double" to 123.321,
            "boolean" to true,
            "array" to listOf("a", "b", "c"),
            "object" to mapOf("key" to "value"),
          ),
      )

    val actual = deserialize(json)
    assertEquals(expected, actual)
  }

  // Helper

  private fun deserialize(string: String): Any? {
    val rdr = StringReader(string)
    val jsonRdr = JsonObjectReader(rdr)
    return fixture.getSut().deserialize(jsonRdr)
  }
}
