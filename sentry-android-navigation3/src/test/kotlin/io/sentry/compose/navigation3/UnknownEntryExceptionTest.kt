package io.sentry.compose.navigation3

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import org.junit.Test

class UnknownEntryExceptionTest {

  @Test
  fun `message includes the serialized unknown entry reason`() {
    val exception = UnknownEntryException(UnknownEntryReason.GENERIC_ENTRY_TYPE)

    assertThat(exception.message).contains("(generic_entry_type)")
  }

  @Test
  fun `has no stack trace`() {
    val exception = UnknownEntryException(UnknownEntryReason.ENTRY_NOT_ANNOTATED)

    assertThat(exception.stackTrace).isEmpty()
  }
}
