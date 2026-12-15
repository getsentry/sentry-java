package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import kotlin.test.assertFailsWith
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import org.junit.Test
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock

/**
 * Runs the default check against the kotlinx.serialization version on the test classpath, which CI
 * also sets to the latest stable release with `-Pnav3TestKotlinx=latestStable`.
 */
class KotlinxCompatibilityCheckTest {

  @Test
  fun `checkKotlinxCompatibility() - succeeds for the kotlinx serialization version on the classpath`() {
    checkKotlinxCompatibility()
  }

  @Test
  fun `checkKotlinxCompatibility() - looks up only the built-in String serializer`() {
    val lookedUpTypes = mutableListOf<Class<*>>()

    checkKotlinxCompatibility { type ->
      lookedUpTypes += type
      String.serializer()
    }

    assertThat(lookedUpTypes).containsExactly(String::class.java)
  }

  @Test
  fun `checkKotlinxCompatibility() - throws the LinkageError the serializer lookup throws`() {
    val error = NoSuchMethodError("serializerOrNull")

    val thrown = assertFailsWith<NoSuchMethodError> { checkKotlinxCompatibility { throw error } }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @OptIn(ExperimentalSerializationApi::class)
  @Test
  fun `checkKotlinxCompatibility() - throws the LinkageError reading the serial name throws`() {
    val error = NoSuchMethodError("getSerialName")
    val descriptor = mock<SerialDescriptor> { on { serialName } doThrow error }
    val serializer =
      object : NamingOnlySerializer<String>() {
        override val descriptor = descriptor
      }

    val thrown = assertFailsWith<NoSuchMethodError> { checkKotlinxCompatibility { serializer } }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @Test
  fun `checkKotlinxCompatibility() - succeeds without reading a serial name when no serializer is found`() {
    checkKotlinxCompatibility { null }
  }
}
