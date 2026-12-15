package io.sentry.compose.navigation3.internal.backstack

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxBackStackEntryMapper
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.kotlin.mock

class ForwardingBackStackEntryMapperTest {

  private data class HomeScreen(val id: String = "home")

  private data class ProfileScreen(val userId: String)

  private data class ProductScreen(val productId: String)

  private data class SettingsScreen(val section: String)

  private val nullMapper = BackStackEntryMapper<Any> { null }
  private val throwingMapper = BackStackEntryMapper<Any> { error("boom") }

  private val lookedUpEntries = mutableListOf<Any>()
  private val recordingBuiltInUnknownEntryReason: (Any) -> UnknownEntryReason? = { entry ->
    lookedUpEntries += entry
    UnknownEntryReason.ENTRY_NOT_ANNOTATED
  }

  @Test
  fun `map() - returns a present result with the current mapper's name and arguments`() {
    val forwardingMapper = ForwardingBackStackEntryMapper {
      BackStackEntryMapper<ProfileScreen> { entry ->
        SentryBackStackEntry("profile-${entry.userId}", mapOf("userId" to entry.userId))
      }
    }

    val result = forwardingMapper.map(ProfileScreen("123"))

    assertThat(result.presentEntry())
      .isEqualTo(SentryBackStackEntry("profile-123", mapOf("userId" to "123")))
  }

  @Test
  fun `map() - returns a present result without arguments if the current mapper omits them`() {
    val forwardingMapper = ForwardingBackStackEntryMapper {
      BackStackEntryMapper<HomeScreen> { SentryBackStackEntry(it.id) }
    }

    val entry = forwardingMapper.map(HomeScreen()).presentEntry()

    assertThat(entry).isEqualTo(SentryBackStackEntry("home"))
    assertThat(entry.arguments).isNull()
  }

  @Test
  fun `map() - returns an absent result with the built-in mapper reason if the current mapper returns null`() {
    val forwardingMapper =
      ForwardingBackStackEntryMapper(
        builtInUnknownEntryReason = { UnknownEntryReason.ENTRY_NOT_ANNOTATED },
      ) {
        nullMapper
      }

    val result = forwardingMapper.map(ProductScreen("sku-1"))

    assertThat(result.absentReason()).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  @Test
  fun `map() - returns an absent result with the unmapped reason if no built-in mapper has a reason for the entry`() {
    val forwardingMapper =
      ForwardingBackStackEntryMapper(builtInUnknownEntryReason = { null }) { nullMapper }

    val result = forwardingMapper.map(HomeScreen())

    assertThat(result.absentReason()).isEqualTo(UnknownEntryReason.UNMAPPED)
  }

  @Test
  fun `map() - returns an absent result with the built-in mapper reason of the entry it was given`() {
    val forwardingMapper =
      ForwardingBackStackEntryMapper(
        builtInUnknownEntryReason = { entry ->
          when (entry) {
            is ProductScreen -> UnknownEntryReason.ENTRY_NOT_ANNOTATED
            is SettingsScreen -> UnknownEntryReason.GENERIC_ENTRY_TYPE
            else -> null
          }
        },
      ) {
        nullMapper
      }

    val productResult = forwardingMapper.map(ProductScreen("sku-1"))
    val settingsResult = forwardingMapper.map(SettingsScreen("privacy"))

    assertThat(productResult.absentReason()).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
    assertThat(settingsResult.absentReason()).isEqualTo(UnknownEntryReason.GENERIC_ENTRY_TYPE)
  }

  @Test
  fun `map() - doesn't look up a built-in mapper reason if the current mapper returns an entry`() {
    val forwardingMapper =
      ForwardingBackStackEntryMapper(
        builtInUnknownEntryReason = recordingBuiltInUnknownEntryReason,
      ) {
        BackStackEntryMapper<Any> { SentryBackStackEntry("Fallback") }
      }

    forwardingMapper.map(ProductScreen("sku-1"))

    assertThat(lookedUpEntries).isEmpty()
  }

  @Test
  fun `map() - propagates the exception the current mapper throws`() {
    val forwardingMapper = ForwardingBackStackEntryMapper { throwingMapper }

    val exception = assertFailsWith<IllegalStateException> { forwardingMapper.map(HomeScreen()) }

    assertThat(exception).hasMessageThat().isEqualTo("boom")
  }

  @Test
  fun `map() - doesn't look up a built-in mapper reason if the current mapper throws`() {
    val forwardingMapper =
      ForwardingBackStackEntryMapper(
        builtInUnknownEntryReason = recordingBuiltInUnknownEntryReason,
      ) {
        throwingMapper
      }

    runCatching { forwardingMapper.map(ProductScreen("sku-1")) }

    assertThat(lookedUpEntries).isEmpty()
  }

  @Test
  fun `map() - forwards to the mapper current when map is called`() {
    var mapper = BackStackEntryMapper<HomeScreen> { SentryBackStackEntry("first") }
    val forwardingMapper = ForwardingBackStackEntryMapper { mapper }
    val first = forwardingMapper.map(HomeScreen())
    mapper = BackStackEntryMapper { SentryBackStackEntry("second") }

    val second = forwardingMapper.map(HomeScreen())

    assertThat(first.presentEntry()).isEqualTo(SentryBackStackEntry("first"))
    assertThat(second.presentEntry()).isEqualTo(SentryBackStackEntry("second"))
  }

  @Test
  fun `map() - hides the current mapper's reads from snapshot observation`() {
    val name = mutableStateOf("home")
    val forwardingMapper = ForwardingBackStackEntryMapper {
      BackStackEntryMapper<HomeScreen> { SentryBackStackEntry(name.value) }
    }

    val reads = observeReads { forwardingMapper.map(HomeScreen()) }

    assertThat(reads).isEqualTo(0)
  }

  @Test
  fun `built-in mapper integration - a custom mapper's own null gets the kotlinx mapper's reason for the type`() {
    val kotlinxMapper = KotlinxBackStackEntryMapper(logger = { mock<ILogger>() })
    val forwardingMapper =
      ForwardingBackStackEntryMapper(
        builtInUnknownEntryReason = kotlinxMapper::unknownEntryReason,
      ) {
        nullMapper
      }
    val resultBeforeKotlinxMapping = forwardingMapper.map(ProductScreen("sku-1"))
    kotlinxMapper.map(ProductScreen("sku-2"))

    val resultAfterKotlinxMapping = forwardingMapper.map(ProductScreen("sku-3"))

    assertThat(resultBeforeKotlinxMapping.absentReason()).isEqualTo(UnknownEntryReason.UNMAPPED)
    assertThat(resultAfterKotlinxMapping.absentReason())
      .isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  private fun MappingResult.presentEntry(): SentryBackStackEntry {
    assertThat(this).isInstanceOf(MappingResult.Present::class.java)
    return (this as MappingResult.Present).entry
  }

  private fun MappingResult.absentReason(): UnknownEntryReason {
    assertThat(this).isInstanceOf(MappingResult.Absent::class.java)
    return (this as MappingResult.Absent).reason
  }

  private fun observeReads(block: () -> Unit): Int {
    var reads = 0
    val snapshot = Snapshot.takeSnapshot(readObserver = { reads++ })
    try {
      snapshot.enter(block)
    } finally {
      snapshot.dispose()
    }
    return reads
  }
}
