package io.sentry.compose.navigation3.internal.backstack.kotlinx

import io.sentry.ILogger
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentSource
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.encodeStructure
import org.mockito.AdditionalAnswers.delegatesTo
import org.mockito.Mockito
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Serializes [Detail] with a descriptor whose shape, its `elementsCount` and `kind`, throws
 * [elementsCountError] and [kindError] when set. Counts every read of the shape in [shapeReads].
 * Encoding reads the descriptor's `kind`, so it throws [kindError] too.
 */
@OptIn(ExperimentalSerializationApi::class)
internal class ShapeThrowingDetailSerializer(
  private val elementsCountError: Throwable? = null,
  private val kindError: Throwable? = null,
) : KSerializer<Detail> {
  var shapeReads = 0

  private val delegate = Detail.serializer().descriptor

  override val descriptor: SerialDescriptor =
    Mockito.mock(SerialDescriptor::class.java, delegatesTo<Any>(delegate)).apply {
      doAnswer {
          shapeReads++
          elementsCountError?.let { error -> throw error }
          delegate.elementsCount
        }
        .whenever(this)
        .elementsCount
      doAnswer {
          shapeReads++
          kindError?.let { error -> throw error }
          delegate.kind
        }
        .whenever(this)
        .kind
    }

  override fun serialize(encoder: Encoder, value: Detail) {
    encoder.encodeStructure(descriptor) { encodeStringElement(descriptor, 0, value.id) }
  }

  override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
}

/**
 * Stands in for the properties encoder's compatibility check, reporting [error] (or `null` if the
 * encoder is compatible), so that mapper tests don't depend on the real check. Counts its runs in
 * [checks].
 */
internal class FakeEncoderCheck(private val error: Throwable? = null) {
  var checks = 0

  fun check(): Throwable? {
    checks++
    return error
  }
}

/**
 * A [KotlinxBackStackEntryMapper] whose serializer lookup returns [serializers] by default. The
 * mapper only looks up `@Serializable` types, so [lookUp] never sees any others. Its compatibility
 * checks find the app's kotlinx.serialization version compatible by default.
 *
 * With `useDefaultLookUp = true`, the mapper uses its real serializer lookup, so [lookUp] and
 * [lookedUpTypes] are unused.
 */
internal class KotlinxMapperFixture
private constructor(
  includeProperties: Boolean,
  useDefaultLookUp: Boolean,
  val encoderCheck: FakeEncoderCheck,
) {
  val logger = mock<ILogger>()

  val detailSerializer = RecordingSerializer(Detail.serializer())
  val searchSerializer = RecordingSerializer(Search.serializer())
  val serializers: Map<Class<*>, KSerializer<*>> =
    mapOf(
      Home::class.java to Home.serializer(),
      Detail::class.java to detailSerializer,
      Search::class.java to searchSerializer,
      WithContextual::class.java to WithContextual.serializer(),
    )

  val lookedUpTypes = mutableListOf<Class<*>>()
  var lookUp: (Class<*>) -> KSerializer<*>? = { serializers[it] }

  val mapper =
    if (useDefaultLookUp) {
      KotlinxBackStackEntryMapper(
        includeProperties = includeProperties,
        checkCompatibility = {},
        checkEncoderCompatibility = encoderCheck::check,
        logger = { logger },
      )
    } else {
      KotlinxBackStackEntryMapper(
        includeProperties = includeProperties,
        lookUpSerializer = {
          lookedUpTypes += it
          lookUp(it)
        },
        checkCompatibility = {},
        checkEncoderCompatibility = encoderCheck::check,
        logger = { logger },
      )
    }

  companion object {
    fun create(
      includeProperties: Boolean = false,
      useDefaultLookUp: Boolean = false,
      encoderCheck: FakeEncoderCheck = FakeEncoderCheck(),
    ) = KotlinxMapperFixture(includeProperties, useDefaultLookUp, encoderCheck)
  }
}

/** Maps [entry] and reads its arguments, which encodes its properties. */
internal fun KotlinxBackStackEntryMapper.mapAndReadArguments(entry: Any): SentryBackStackEntry? =
  map(entry)?.also { it.arguments?.size }

/**
 * Maps [entry] and writes its arguments to a sink with a budget of its own, as the argument
 * sanitizer does, which encodes its properties. Ignores the [DropArgumentsException] a failure
 * throws.
 */
internal fun KotlinxBackStackEntryMapper.mapAndWriteArguments(entry: Any) {
  val arguments = map(entry)?.arguments as ArgumentSource
  try {
    arguments.writeTo(TreeArgumentSink(ArgumentBudget()))
  } catch (_: DropArgumentsException) {}
}
