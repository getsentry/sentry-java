package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.common.UnknownEntryReasonSource
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import kotlin.test.assertFailsWith
import org.junit.Test

class DeferredBackStackEntryMapperTest {

  @Test
  fun `doesn't create the delegate mapper before it maps an entry`() {
    val fixture = Fixture.create()

    assertThat(fixture.creations).isEqualTo(0)
  }

  // map()

  @Test
  fun `map() - creates the delegate mapper on the first call and returns its result for the entry`() {
    val fixture = Fixture.create()
    val deferredMapper = fixture.deferredMapper

    val mapped = deferredMapper.map("home")

    assertThat(mapped).isEqualTo(SentryBackStackEntry("mapped home"))
    assertThat(fixture.creations).isEqualTo(1)
  }

  @Test
  fun `map() - reuses the created delegate mapper for later entries`() {
    val fixture = Fixture.create()
    val deferredMapper = fixture.deferredMapper
    deferredMapper.map("home")

    val mapped = listOf("detail", "settings").map(deferredMapper::map)

    assertThat(mapped)
      .containsExactly(
        SentryBackStackEntry("mapped detail"),
        SentryBackStackEntry("mapped settings"),
      )
      .inOrder()
    assertThat(fixture.creations).isEqualTo(1)
  }

  @Test
  fun `map() - propagates the exception thrown while creating the delegate mapper`() {
    val exception = IllegalStateException("creation failed")
    val fixture = Fixture.create(creationFailure = exception)
    val deferredMapper = fixture.deferredMapper

    val thrown = assertFailsWith<IllegalStateException> { deferredMapper.map("home") }

    assertThat(thrown).isSameInstanceAs(exception)
  }

  @Test
  fun `map() - creates the delegate mapper again after creating it threw`() {
    val fixture = Fixture.create(creationFailure = IllegalStateException("creation failed"))
    val deferredMapper = fixture.deferredMapper
    assertFailsWith<IllegalStateException> { deferredMapper.map("home") }
    fixture.creationFailure = null

    val mapped = deferredMapper.map("home")

    assertThat(mapped).isEqualTo(SentryBackStackEntry("mapped home"))
    assertThat(fixture.creations).isEqualTo(2)
  }

  // unknownEntryReason()

  @Test
  fun `unknownEntryReason() - returns the reason the created delegate mapper gives for the entry`() {
    val delegateMapper =
      UnnamingMapper(
        reasons =
          mapOf(
            "home" to UnknownEntryReason.ENTRY_NOT_ANNOTATED,
            "detail" to UnknownEntryReason.GENERIC_ENTRY_TYPE,
          ),
      )
    val fixture = Fixture.create(delegateMapper = delegateMapper)
    val deferredMapper = fixture.deferredMapper
    deferredMapper.map("home")

    val reasons = listOf("home", "detail").map(deferredMapper::unknownEntryReason)

    assertThat(reasons)
      .containsExactly(
        UnknownEntryReason.ENTRY_NOT_ANNOTATED,
        UnknownEntryReason.GENERIC_ENTRY_TYPE,
      )
      .inOrder()
  }

  @Test
  fun `unknownEntryReason() - returns null when the created delegate mapper has no reason for the entry`() {
    val delegateMapper =
      UnnamingMapper(reasons = mapOf("home" to UnknownEntryReason.ENTRY_NOT_ANNOTATED))
    val fixture = Fixture.create(delegateMapper = delegateMapper)
    val deferredMapper = fixture.deferredMapper
    deferredMapper.map("home")

    val reason = deferredMapper.unknownEntryReason("detail")

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - returns null when the created delegate mapper can't give unknown entry reasons`() {
    val fixture = Fixture.create(delegateMapper = { null })
    val deferredMapper = fixture.deferredMapper
    deferredMapper.map("home")

    val reason = deferredMapper.unknownEntryReason("home")

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - returns null without creating the delegate mapper before it maps an entry`() {
    val delegateMapper =
      UnnamingMapper(reasons = mapOf("home" to UnknownEntryReason.ENTRY_NOT_ANNOTATED))
    val fixture = Fixture.create(delegateMapper = delegateMapper)
    val deferredMapper = fixture.deferredMapper

    val reason = deferredMapper.unknownEntryReason("home")

    assertThat(reason).isNull()
    assertThat(fixture.creations).isEqualTo(0)
  }

  @Test
  fun `unknownEntryReason() - returns null without creating the delegate mapper again after creating it threw`() {
    val fixture = Fixture.create(creationFailure = IllegalStateException("creation failed"))
    val deferredMapper = fixture.deferredMapper
    assertFailsWith<IllegalStateException> { deferredMapper.map("home") }
    fixture.creationFailure = null

    val reason = deferredMapper.unknownEntryReason("home")

    assertThat(reason).isNull()
    assertThat(fixture.creations).isEqualTo(1)
  }

  /** A delegate mapper that names no entry and gives [reasons]' reason for each entry in it. */
  private class UnnamingMapper(private val reasons: Map<Any, UnknownEntryReason>) :
    BackStackEntryMapper<Any>, UnknownEntryReasonSource {
    override fun map(backStackEntry: Any): SentryBackStackEntry? = null

    override fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason? =
      reasons[backStackEntry]
  }

  private class Fixture
  private constructor(
    var creationFailure: RuntimeException?,
    private val delegateMapper: BackStackEntryMapper<Any>,
  ) {
    var creations = 0
      private set

    val deferredMapper = DeferredBackStackEntryMapper {
      creations++
      creationFailure?.let { throw it }
      delegateMapper
    }

    companion object {
      fun create(
        creationFailure: RuntimeException? = null,
        delegateMapper: BackStackEntryMapper<Any> = BackStackEntryMapper {
          SentryBackStackEntry("mapped $it")
        },
      ) = Fixture(creationFailure, delegateMapper)
    }
  }
}
