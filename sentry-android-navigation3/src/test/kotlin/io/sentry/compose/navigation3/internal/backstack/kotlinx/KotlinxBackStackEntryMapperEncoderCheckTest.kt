package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.common.INCOMPATIBLE_KOTLINX_ADVICE
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions

/** How [KotlinxBackStackEntryMapper] acts on what its properties encoder check finds. */
class KotlinxBackStackEntryMapperEncoderCheckTest {

  @Test
  fun `logs nothing when created with properties included for a kotlinx version its encoder check finds compatible`() {
    val fixture =
      KotlinxMapperFixture.create(includeProperties = true, encoderCheck = FakeEncoderCheck())

    fixture.mapper

    verifyNoInteractions(fixture.logger)
  }

  @Test
  fun `checks the properties encoder once when created with properties included`() {
    val encoderCheck = FakeEncoderCheck()
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    repeat(3) { mapper.mapAndReadArguments(Detail("$it")) }

    assertThat(encoderCheck.checks).isEqualTo(1)
  }

  @Test
  fun `never checks the properties encoder when properties are excluded`() {
    // No incompatible check is logged, as the encoder check isn't run when properties are excluded.
    val encoderCheck = FakeEncoderCheck(NoSuchMethodError())
    val fixture =
      KotlinxMapperFixture.create(includeProperties = false, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail"))
    assertThat(encoderCheck.checks).isEqualTo(0)
    verifyNoInteractions(fixture.logger)
  }

  @Test
  fun `keeps the name and records only the encoding failure when the properties encoder is incompatible`() {
    val encoderCheck = FakeEncoderCheck(NoSuchMethodError())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = listOf(mapper.map(Detail("1")), mapper.map(Search("shoes")))

    assertThat(mapped)
      .containsExactly(
        SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)),
        SentryBackStackEntry("Search", droppedBy(ArgumentDropReason.ENCODING_FAILED)),
      )
      .inOrder()
  }

  @Test
  fun `keeps the name and records only the encoding failure when the properties encoder can't link`() {
    // Runs the LinkageError through the real check's failure handling instead of returning it.
    val mapper =
      KotlinxBackStackEntryMapper(
        includeProperties = true,
        lookUpSerializer = { Detail.serializer() },
        checkCompatibility = {},
        checkEncoderCompatibility = { kotlinxEncoderIncompatibility { throw NoSuchMethodError() } },
        logger = { mock() },
      )

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `records no arguments for objects when the properties encoder is incompatible`() {
    val encoderCheck = FakeEncoderCheck(NoSuchMethodError())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = mapper.map(Home)

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Home", arguments = null))
  }

  @Test
  fun `doesn't encode properties when the properties encoder is incompatible`() {
    val encoderCheck = FakeEncoderCheck(NoSuchMethodError())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    mapper.mapAndReadArguments(Detail("1"))
    mapper.mapAndWriteArguments(Detail("2"))

    assertThat(fixture.detailSerializer.serialized).isEmpty()
  }

  @Test
  fun `logs a warning with the error and compatibility advice when created for an incompatible properties encoder`() {
    val error = NoSuchMethodError("encodeStructure")
    val encoderCheck = FakeEncoderCheck(error)
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)

    val message = argumentCaptor<String>()
    verify(fixture.logger, times(1)).log(eq(SentryLevel.WARNING), message.capture(), eq(error))
    assertThat(message.firstValue)
      .startsWith(
        "Nav3 SerialNameAndProperties is incompatible with this app's kotlinx.serialization " +
          "version.",
      )
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `logs nothing more for entries mapped when the properties encoder is incompatible`() {
    val error = NoSuchMethodError()
    val encoderCheck = FakeEncoderCheck(error)
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    repeat(3) {
      mapper.mapAndReadArguments(Detail("$it"))
      mapper.mapAndWriteArguments(Search("$it"))
    }

    verify(fixture.logger, times(1)).log(eq(SentryLevel.WARNING), any<String>(), eq(error))
    verifyNoMoreInteractions(fixture.logger)
  }

  @Test
  fun `keeps the name and records only the encoding failure when the encoder fails without a LinkageError`() {
    val encoderCheck = FakeEncoderCheck(NullPointerException())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `records no arguments for objects when the encoder fails without a LinkageError`() {
    val encoderCheck = FakeEncoderCheck(NullPointerException())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = mapper.map(Home)

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Home", arguments = null))
  }

  @Test
  fun `doesn't encode properties when the encoder fails without a LinkageError`() {
    val encoderCheck = FakeEncoderCheck(NullPointerException())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    mapper.mapAndReadArguments(Detail("1"))
    mapper.mapAndWriteArguments(Detail("2"))

    assertThat(fixture.detailSerializer.serialized).isEmpty()
  }

  @Test
  fun `logs a warning with the error and compatibility advice when the encoder fails without a LinkageError`() {
    val error = NullPointerException("encodeStructure")
    val encoderCheck = FakeEncoderCheck(error)
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)

    val message = argumentCaptor<String>()
    verify(fixture.logger, times(1)).log(eq(SentryLevel.WARNING), message.capture(), eq(error))
    assertThat(message.firstValue)
      .startsWith(
        "Nav3 SerialNameAndProperties is incompatible with this app's kotlinx.serialization " +
          "version.",
      )
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `keeps the name and records only the encoding failure when the encoder produces unexpected output`() {
    val encoderCheck = FakeEncoderCheck(EncoderProducedUnexpectedOutput())
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `logs a warning with the mismatch error and compatibility advice when the encoder produces unexpected output`() {
    val error = EncoderProducedUnexpectedOutput()
    val encoderCheck = FakeEncoderCheck(error)
    val fixture = KotlinxMapperFixture.create(includeProperties = true, encoderCheck = encoderCheck)

    val message = argumentCaptor<String>()
    verify(fixture.logger, times(1)).log(eq(SentryLevel.WARNING), message.capture(), eq(error))
    assertThat(message.firstValue)
      .startsWith(
        "Nav3 SerialNameAndProperties is incompatible with this app's kotlinx.serialization " +
          "version.",
      )
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }
}
