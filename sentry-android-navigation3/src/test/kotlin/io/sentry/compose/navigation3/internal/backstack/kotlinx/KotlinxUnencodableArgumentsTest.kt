package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.common.ArgumentSink
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

class KotlinxUnencodableArgumentsTest {

  @Test
  fun `reads as only the encoding failure`() {
    val arguments: Map<String, Any?> = KotlinxUnencodableArguments

    assertThat(arguments)
      .containsExactly(
        ArgumentDropReason.ARGUMENT_DROP_REASON_KEY,
        ArgumentDropReason.ENCODING_FAILED.serializedValue,
      )
  }

  @Test
  fun `writeTo() - drops the arguments as an unlogged encoding failure without writing to the sink`() {
    val sink = mock<ArgumentSink>()

    val thrown =
      assertFailsWith<DropArgumentsException> { KotlinxUnencodableArguments.writeTo(sink) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(thrown.warning).isNull()
    verifyNoInteractions(sink)
  }
}
