package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertWithMessage
import io.sentry.ILogger
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.BackStackConverter.RetentionPolicy
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_DEPTH
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_VALUES
import io.sentry.util.UrlUtils.SENSITIVE_DATA_SUBSTITUTE
import kotlin.jvm.JvmInline
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Converts each scenario's back stack along every [ArgumentPath] by which a host app can hand
 * `SerialNameAndProperties`' arguments to Sentry, and checks that all of them record the same
 * arguments and drop reasons.
 *
 * The paths differ in how they spend the update's argument budget: the built-in mapper's arguments
 * encode straight into the update's budget, or replay a copy cached by an earlier read, while a
 * wrapper's copy is encoded with a budget of its own. Each scenario runs along all of them, so a
 * new scenario can't cover one path and miss another. The intended differences are stated in the
 * scenario: an entry over an update-wide limit seen through a wrapper, as
 * [Scenario.expectedWrapped], and an entry whose encoding failed after a read, which spends none of
 * the update's budget, as [Scenario.expectedReadFirst].
 *
 * Limits are covered by one that drops older entries' arguments and one that doesn't. Their
 * enforcement is covered by `TreeArgumentSinkTest` and the encoder suites.
 *
 * Each back stack is ordered top first, as [BackStackObserver] converts it.
 */
class SerialNameAndPropertiesParityTest {

  @Serializable @SerialName("Cart") private data class CartRoute(val cartId: String)

  @Serializable private data class Address(val city: String, val zip: Int)

  private enum class Delivery {
    STANDARD,
    EXPRESS,
  }

  @Serializable
  @SerialName("Order")
  private data class OrderRoute(
    val orderId: Long,
    val gift: Boolean,
    val note: String?,
    val delivery: Delivery,
    val address: Address,
    val tags: List<String>,
    val quantities: Map<String, Int>,
  )

  @Serializable @SerialName("Catalog") private data class CatalogRoute(val prices: Map<String, Int>)

  @Serializable @SerialName("Nested") private data class NestedRoute(val child: NestedRoute?)

  @Serializable(with = UnencodableSerializer::class) private class UnencodableRoute

  @Serializable private data class LateFailingProperties(val values: List<Int>)

  @Serializable(with = LateFailingSerializer::class)
  private class LateFailingRoute(val values: List<Int>)

  /**
   * Encodes a [LateFailingRoute]'s properties, then throws, as a serializer that fails late might.
   */
  private object LateFailingSerializer : KSerializer<LateFailingRoute> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor("LateFailing") { element<List<Int>>("values") }

    override fun serialize(encoder: Encoder, value: LateFailingRoute) {
      LateFailingProperties.serializer().serialize(encoder, LateFailingProperties(value.values))
      error("Failed after encoding")
    }

    override fun deserialize(decoder: Decoder): LateFailingRoute =
      throw UnsupportedOperationException()
  }

  /** A map key whose underlying property's name (`token`) is sensitive. */
  @Serializable @JvmInline private value class SecretKey(val token: String)

  @Serializable
  @SerialName("Headers")
  private data class HeadersRoute(val headers: Map<SecretKey, String>)

  /** Throws when encoding an [UnencodableRoute], as a broken host app serializer might. */
  private object UnencodableSerializer : KSerializer<UnencodableRoute> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor("Unencodable") { element<String>("email") }

    override fun serialize(encoder: Encoder, value: UnencodableRoute) {
      error("Can't encode")
    }

    override fun deserialize(decoder: Decoder): UnencodableRoute =
      throw UnsupportedOperationException()
  }

  /** One way a host app can hand `SerialNameAndProperties`' arguments to Sentry. */
  private enum class ArgumentPath {
    /** Returns the built-in mapper's entry, whose arguments encode as Sentry writes them. */
    BUILT_IN,

    /**
     * Reads the built-in mapper's arguments, then returns its entry, which replays that read, or
     * drops the arguments without spending the budget if the read failed to encode.
     */
    READ_FIRST,

    /** Returns a copy of the built-in mapper's arguments, with one key filtered out. */
    WRAPPED,

    /** Returns a plain map equal to what the built-in mapper encodes. */
    PLAIN,
  }

  /**
   * A back stack and what every [ArgumentPath] should record for it, in serialized form.
   *
   * [plainEntries] pairs each entry with an equivalent plain-map entry for [ArgumentPath.PLAIN], or
   * is `null` if some entry has none, e.g., because it can't be encoded.
   */
  private class Scenario(
    val backStack: List<Any>,
    val plainEntries: Map<Any, SentryBackStackEntry>?,
    val expected: List<Map<String, Any?>>,
    val expectedWrapped: List<Map<String, Any?>> = expected,
    val expectedReadFirst: List<Map<String, Any?>> = expected,
  )

  private val cart = CartRoute(cartId = "c-1")
  private val plainCart = SentryBackStackEntry("Cart", mapOf("cartId" to "c-1"))
  private val recordedCart =
    mapOf("entry" to "/Cart", "entry_arguments" to mapOf("cartId" to "c-1"))

  private val logger = mock<ILogger>()

  @Test
  fun `every path records the same arguments for entries within the argument limits`() {
    val order =
      OrderRoute(
        orderId = 42L,
        gift = true,
        note = null,
        delivery = Delivery.EXPRESS,
        address = Address(city = "Vienna", zip = 1010),
        tags = listOf("new", "sale"),
        quantities = mapOf("apple" to 2, "pear" to 3),
      )
    val plainOrder =
      SentryBackStackEntry(
        "Order",
        mapOf(
          "orderId" to 42L,
          "gift" to true,
          "note" to null,
          "delivery" to Delivery.EXPRESS,
          "address" to mapOf("city" to "Vienna", "zip" to 1010),
          "tags" to listOf("new", "sale"),
          "quantities" to mapOf("apple" to 2, "pear" to 3),
        ),
      )

    assertEveryPathRecords(
      Scenario(
        backStack = listOf(order, cart),
        plainEntries = mapOf(order to plainOrder, cart to plainCart),
        expected =
          listOf(
            mapOf(
              "entry" to "/Order",
              "entry_arguments" to
                mapOf(
                  "orderId" to 42L,
                  "gift" to true,
                  "note" to null,
                  "delivery" to "EXPRESS",
                  "address" to mapOf("city" to "Vienna", "zip" to 1010),
                  "tags" to listOf("new", "sale"),
                  "quantities" to mapOf("apple" to 2, "pear" to 3),
                ),
            ),
            recordedCart,
          ),
      ),
    )
  }

  @Test
  fun `every path drops an entry's arguments over the value limit, and only a wrapper keeps older entries'`() {
    // The prices map and its MAX_ARGUMENT_VALUES + 1 entries are MAX_ARGUMENT_VALUES + 2 values,
    // over the limit of MAX_ARGUMENT_VALUES per update.
    val prices = (0..MAX_ARGUMENT_VALUES).associate { "item$it" to it }
    val catalog = CatalogRoute(prices = prices)
    val droppedCatalog =
      mapOf(
        "entry" to "/Catalog",
        "entry_arguments" to mapOf("dropped_by_sentry" to "max_argument_count_exceeded"),
      )

    assertEveryPathRecords(
      Scenario(
        backStack = listOf(catalog, cart),
        plainEntries =
          mapOf(
            catalog to SentryBackStackEntry("Catalog", mapOf("prices" to prices)),
            cart to plainCart,
          ),
        expected =
          listOf(
            droppedCatalog,
            mapOf(
              "entry" to "/Cart",
              "entry_arguments" to mapOf("dropped_by_sentry" to "max_argument_count_exceeded"),
            ),
          ),
        // The wrapper's copy was encoded with its own budget, so Sentry receives the drop reason
        // as an ordinary argument and older entries keep theirs.
        expectedWrapped = listOf(droppedCatalog, recordedCart),
      ),
    )
  }

  @Test
  fun `every path drops the arguments of an entry nested past the depth limit, but not of older entries`() {
    // The innermost child is nested one level past the depth limit of MAX_ARGUMENT_DEPTH.
    val nested = nestedRoute(levels = MAX_ARGUMENT_DEPTH + 1)

    assertEveryPathRecords(
      Scenario(
        backStack = listOf(nested, cart),
        plainEntries =
          mapOf(
            nested to
              SentryBackStackEntry("Nested", plainNestedArguments(levels = MAX_ARGUMENT_DEPTH + 1)),
            cart to plainCart,
          ),
        expected =
          listOf(
            mapOf(
              "entry" to "/Nested",
              "entry_arguments" to mapOf("dropped_by_sentry" to "invalid_structure"),
            ),
            recordedCart,
          ),
      ),
    )
  }

  @Test
  fun `every path records the same encoding failure for an entry that can't be encoded`() {
    assertEveryPathRecords(
      Scenario(
        backStack = listOf(UnencodableRoute(), cart),
        plainEntries = null,
        expected =
          listOf(
            mapOf(
              "entry" to "/Unencodable",
              "entry_arguments" to mapOf("dropped_by_sentry" to "encoding_failed"),
            ),
            recordedCart,
          ),
      ),
    )
  }

  @Test
  fun `only the built-in path spends the budget an entry wrote before its encoding failed`() {
    // The late-failing entry writes its list and MAX_ARGUMENT_VALUES - 2 elements before it throws,
    // which leaves one value, too few for the catalog's map and its one price.
    val lateFailing = LateFailingRoute(values = List(MAX_ARGUMENT_VALUES - 2) { it })
    val catalog = CatalogRoute(prices = mapOf("item" to 1))
    val failedLateFailing =
      mapOf(
        "entry" to "/LateFailing",
        "entry_arguments" to mapOf("dropped_by_sentry" to "encoding_failed"),
      )
    val catalogKeepsItsPrices =
      listOf(
        failedLateFailing,
        mapOf("entry" to "/Catalog", "entry_arguments" to mapOf("prices" to mapOf("item" to 1))),
      )

    assertEveryPathRecords(
      Scenario(
        backStack = listOf(lateFailing, catalog),
        plainEntries = null,
        expected =
          listOf(
            failedLateFailing,
            mapOf(
              "entry" to "/Catalog",
              "entry_arguments" to mapOf("dropped_by_sentry" to "max_argument_count_exceeded"),
            ),
          ),
        // The wrapper's copy was encoded with its own budget, so Sentry receives only the drop
        // reason, as an ordinary argument.
        expectedWrapped = catalogKeepsItsPrices,
        // A copy that failed to encode when read spends none of the update's budget.
        expectedReadFirst = catalogKeepsItsPrices,
      ),
    )
  }

  @Test
  fun `every path spends the budget of one entry for map entries whose keys are filtered`() {
    // The headers map and its single filtered entry are 2 values, which leaves exactly enough for
    // the catalog's map and its MAX_ARGUMENT_VALUES - 3 prices. Charging for every filtered entry
    // would push the catalog over the limit.
    val headers =
      HeadersRoute(
        mapOf(SecretKey("a") to "secret-a", SecretKey("b") to "secret-b", SecretKey("c") to "x"),
      )
    val prices = (0 until MAX_ARGUMENT_VALUES - 3).associate { "item$it" to it }
    val catalog = CatalogRoute(prices = prices)
    val filteredHeaders = mapOf(SENSITIVE_DATA_SUBSTITUTE to SENSITIVE_DATA_SUBSTITUTE)

    assertEveryPathRecords(
      Scenario(
        backStack = listOf(headers, catalog),
        plainEntries =
          mapOf(
            headers to SentryBackStackEntry("Headers", mapOf("headers" to filteredHeaders)),
            catalog to SentryBackStackEntry("Catalog", mapOf("prices" to prices)),
          ),
        expected =
          listOf(
            mapOf("entry" to "/Headers", "entry_arguments" to mapOf("headers" to filteredHeaders)),
            mapOf("entry" to "/Catalog", "entry_arguments" to mapOf("prices" to prices)),
          ),
      ),
    )
  }

  /** Converts [scenario]'s back stack along every [ArgumentPath] and checks what each records. */
  private fun assertEveryPathRecords(scenario: Scenario) {
    for (path in ArgumentPath.entries) {
      val mapper = mapperFor(path, scenario) ?: continue
      val expected =
        when (path) {
          ArgumentPath.WRAPPED -> scenario.expectedWrapped
          ArgumentPath.READ_FIRST -> scenario.expectedReadFirst
          else -> scenario.expected
        }

      val recorded = convert(scenario.backStack, mapper).serialize()

      assertWithMessage("arguments recorded along $path").that(recorded).isEqualTo(expected)
    }
  }

  /** Returns the mapper for [path], or `null` if [scenario] can't run along it. */
  private fun mapperFor(path: ArgumentPath, scenario: Scenario): BackStackEntryMapper<Any>? {
    val builtIn = BackStackEntryMapper.SerialNameAndProperties
    return when (path) {
      ArgumentPath.BUILT_IN -> builtIn
      ArgumentPath.READ_FIRST ->
        BackStackEntryMapper { entry -> builtIn.map(entry)?.also { it.arguments?.size } }
      // Removes the `email` argument, as the mapper's KDoc documents.
      ArgumentPath.WRAPPED ->
        BackStackEntryMapper { entry ->
          builtIn.map(entry)?.let { mapped ->
            SentryBackStackEntry(mapped.name, mapped.arguments?.filterKeys { it != "email" })
          }
        }
      ArgumentPath.PLAIN ->
        scenario.plainEntries?.let { plainEntries ->
          BackStackEntryMapper { entry -> plainEntries.getValue(entry) }
        }
    }
  }

  private fun convert(
    backStack: List<Any>,
    entryMapper: BackStackEntryMapper<Any>,
  ): List<NormalizedSentryBackStackEntry> =
    BackStackConverter(ForwardingBackStackEntryMapper { entryMapper }, logger)
      .convert(backStack, RetentionPolicy.KEEP_FIRST)

  /** A [NestedRoute] wrapping [levels] more of them, the innermost with no child. */
  private fun nestedRoute(levels: Int): NestedRoute {
    var route = NestedRoute(child = null)
    repeat(levels) { route = NestedRoute(child = route) }
    return route
  }

  /** The plain map equivalent of [nestedRoute]'s arguments. */
  private fun plainNestedArguments(levels: Int): Map<String, Any?> {
    var arguments = mapOf<String, Any?>("child" to null)
    repeat(levels) { arguments = mapOf("child" to arguments) }
    return arguments
  }
}
