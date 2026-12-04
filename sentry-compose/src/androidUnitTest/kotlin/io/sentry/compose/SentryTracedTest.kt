package io.sentry.compose

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.ISpan
import io.sentry.ITransaction
import io.sentry.NoOpSpan
import io.sentry.Sentry
import io.sentry.SentryDate
import io.sentry.SentryOptions
import io.sentry.SpanStatus
import io.sentry.TransactionOptions
import kotlin.test.assertFailsWith
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SentryTracedTest {

  // Register ComponentActivity explicitly so Robolectric can launch createAndComposeRule.
  // Context: https://github.com/robolectric/robolectric/pull/4736#issuecomment-1831034882
  @get:Rule(order = 1)
  val addActivityToRobolectricRule =
    object : TestWatcher() {
      override fun starting(description: Description?) {
        super.starting(description)
        val appContext: Application = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(appContext.packageManager)
          .addActivityIfNotPresent(
            ComponentName(appContext.packageName, ComponentActivity::class.java.name),
          )
      }
    }

  @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

  private val backDispatcher = TestNavigationEventDispatcherOwner()

  @After
  fun tearDown() {
    rule.runOnUiThread { Sentry.close() }
    Sentry.close()
  }

  @Test
  fun `records a composition span for the initial composition`() {
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(tx) { SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) } }
    }
    tx.waitForSpanCount(OP_COMPOSE, 1)

    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(1)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
    assertThat(
        tx.singleSpan(OP_PARENT_COMPOSITION).startDate.isAfter(tx.singleSpan(OP_COMPOSE).startDate),
      )
      .isFalse()
  }

  @Test
  fun `falls back to the current transaction when no owner span is provided via LocalSentrySpan`() {
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent { SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) } }

    tx.waitForSpanCount(OP_COMPOSE, 1)

    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(1)
  }

  @Test
  fun `renders content without spans when no live owner span is available`() {
    rule.runOnUiThread { Sentry.close() }

    rule.setContent {
      SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp).testTag("content")) }
    }
    rule.waitForIdle()

    rule.onNodeWithTag("content").assertExists()
  }

  @Test
  fun `renders content without spans when provided owner span is a no-op`() {
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(NoOpSpan.getInstance()) {
        SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp).testTag("content")) }
      }
    }
    rule.waitForIdle()

    rule.onNodeWithTag("content").assertExists()
    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(0)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(0)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
    assertThat(tx.countSpans(OP_RENDER)).isEqualTo(0)
  }

  @Test
  fun `renders content without spans when provided owner span is finished`() {
    val tx = initSentryAndStartTransaction("tx")
    rule.runOnUiThread { tx.finish() }

    rule.setContent {
      ProvideSentrySpan(tx) {
        SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp).testTag("content")) }
      }
    }
    rule.waitForIdle()

    rule.onNodeWithTag("content").assertExists()
    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(0)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(0)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
    assertThat(tx.countSpans(OP_RENDER)).isEqualTo(0)
  }

  @Test
  fun `does not create spans when origin is ignored`() {
    val tx =
      initSentryAndStartTransaction("tx") { options ->
        options.setIgnoredSpanOrigins(listOf(OP_TRACE_ORIGIN))
      }

    rule.setContent {
      ProvideSentrySpan(tx) {
        SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp).testTag("content")) }
      }
    }
    rule.waitForIdle()
    drawContent()

    rule.onNodeWithTag("content").assertExists()
    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(0)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(0)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
    assertThat(tx.countSpans(OP_RENDER)).isEqualTo(0)
  }

  @Test
  fun `sibling traced composables with the same owner share the composition parent`() {
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(tx) {
        Column {
          SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) }
          SentryTraced(tag = "add_to_cart_button") { Box(Modifier.size(1.dp)) }
        }
      }
    }

    tx.waitForSpanCount(OP_COMPOSE, 2)

    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
  }

  @Test
  fun `sibling traced composables with the same owner share the render parent`() {
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(tx) {
        Column {
          SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) }
          SentryTraced(tag = "add_to_cart_button") { Box(Modifier.size(1.dp)) }
        }
      }
    }
    tx.waitForSpanCount(OP_COMPOSE, 2)

    drawContent()
    tx.waitForSpanCount(OP_RENDER, 2)

    val renderParent = tx.singleSpan(OP_PARENT_RENDER)
    val renderSpans = tx.spans.filter { it.operation == OP_RENDER }
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(1)
    assertThat(renderSpans).hasSize(2)
    renderSpans.forEach { renderSpan ->
      assertThat(renderParent.startDate.isAfter(renderSpan.startDate)).isFalse()
    }
    assertThat(renderSpans.map { it.parentSpanId })
      .containsExactly(
        renderParent.spanContext.spanId,
        renderParent.spanContext.spanId,
      )
  }

  @Test
  fun `records at most one composition span and one render span per owner span`() {
    var step by mutableStateOf(0)
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(tx) {
        val currentStep = step
        SentryTraced(tag = "product_info") {
          Box(Modifier.size((currentStep + 1).dp).testTag("content-$currentStep"))
        }
      }
    }
    tx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    tx.waitForSpanCount(OP_RENDER, 1)

    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    rule.onNodeWithTag("content-1").assertExists()
    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(1)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(1)
    assertThat(tx.countSpans(OP_RENDER)).isEqualTo(1)
  }

  @Test
  fun `preserves content state after tracing completes`() {
    var step by mutableStateOf(0)
    var rememberedInstanceCount = 0
    var disposeCount = 0
    var rememberedState: Any? = null
    val tx = initSentryAndStartTransaction("tx")

    rule.setContent {
      ProvideSentrySpan(tx) {
        val currentStep = step
        SentryTraced(tag = "product_info") {
          val state = remember {
            rememberedInstanceCount++
            Any()
          }
          DisposableEffect(Unit) { onDispose { disposeCount++ } }
          rememberedState = state
          Box(Modifier.size((currentStep + 1).dp).testTag("content-$currentStep"))
        }
      }
    }
    tx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    tx.waitForSpanCount(OP_RENDER, 1)
    val firstRememberedState = rememberedState

    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    rule.onNodeWithTag("content-1").assertExists()
    assertThat(rememberedInstanceCount).isEqualTo(1)
    assertThat(disposeCount).isEqualTo(0)
    assertThat(rememberedState).isSameInstanceAs(firstRememberedState)
  }

  @Test
  fun `starts recording once an owner span becomes available`() {
    var step by mutableStateOf(0)
    var sentrySpan by mutableStateOf<ISpan>(NoOpSpan.getInstance())

    rule.runOnUiThread { Sentry.close() }
    rule.setContent {
      ProvideSentrySpan(sentrySpan) {
        val currentStep = step
        key(currentStep) {
          SentryTraced(tag = "late-transaction-$currentStep") { Box(Modifier.size(1.dp)) }
        }
      }
    }
    rule.waitForIdle()

    val tx = initSentryAndStartTransaction("tx")
    rule.runOnIdle {
      sentrySpan = tx
      step = 1
    }
    rule.waitForIdle()

    tx.waitForSpanCount(OP_COMPOSE, 1)

    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(tx.countSpans(OP_COMPOSE)).isEqualTo(1)
  }

  @Test
  fun `records spans under replacement owner after previous owner finishes`() {
    var step by mutableStateOf(0)
    val firstTx = initSentryAndStartTransaction("first-tx")
    var sentrySpan by mutableStateOf<ISpan>(firstTx)

    rule.setContent {
      ProvideSentrySpan(sentrySpan) {
        val currentStep = step
        key(currentStep) {
          SentryTraced(tag = "transaction-$currentStep") { Box(Modifier.size(1.dp)) }
        }
      }
    }
    firstTx.waitForSpanCount(OP_COMPOSE, 1)

    lateinit var secondTx: ITransaction
    rule.runOnUiThread {
      firstTx.finish()
      secondTx = startBoundTransaction("second-tx")
    }
    rule.runOnIdle {
      sentrySpan = secondTx
      step = 1
    }
    rule.waitForIdle()

    secondTx.waitForSpanCount(OP_COMPOSE, 1)

    assertThat(firstTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_COMPOSE)).isEqualTo(1)
  }

  @Test
  fun `records a new span group when the owner span changes for the same composable node`() {
    val firstTx = initSentryAndStartTransaction("first-tx")
    var sentrySpan by mutableStateOf<ISpan>(firstTx)

    rule.setContent {
      ProvideSentrySpan(sentrySpan) {
        SentryTraced(tag = "transaction") { Box(Modifier.size(1.dp)) }
      }
    }
    firstTx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    firstTx.waitForSpanCount(OP_RENDER, 1)

    lateinit var secondTx: ITransaction
    rule.runOnUiThread {
      firstTx.finish()
      secondTx = startBoundTransaction("second-tx")
    }
    rule.runOnIdle { sentrySpan = secondTx }
    rule.waitForIdle()

    secondTx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    secondTx.waitForSpanCount(OP_RENDER, 1)

    assertThat(firstTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(firstTx.countSpans(OP_PARENT_RENDER)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_COMPOSE)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_PARENT_RENDER)).isEqualTo(1)
    assertThat(secondTx.countSpans(OP_RENDER)).isEqualTo(1)
  }

  @Test
  fun `failed composition does not emit parent spans`() {
    val tx = initSentryAndStartTransaction("tx")

    assertFailsWith<IllegalStateException> {
      rule.setContent {
        ProvideSentrySpan(tx) { SentryTraced(tag = "throws") { error("boom") } }
      }
    }

    assertThat(tx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(0)
    assertThat(tx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
  }

  @Test
  fun `render spans use the owner captured during composition`() {
    val placeContent = mutableStateOf(false)
    val compositionTx = initSentryAndStartTransaction("composition-tx")

    rule.setContent {
      Layout(
        content = {
          SentryTraced(
            tag = "traced",
            modifier = Modifier.fillMaxSize(),
            enableUserInteractionTracing = false,
          ) {}
        },
      ) { measurables, constraints ->
        val placeable = measurables.single().measure(constraints)
        layout(placeable.width, placeable.height) {
          if (placeContent.value) {
            placeable.place(0, 0)
          }
        }
      }
    }
    rule.waitForIdle()

    assertThat(compositionTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(compositionTx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)

    lateinit var renderingTx: ITransaction
    rule.runOnUiThread {
      renderingTx = startBoundTransaction("rendering-tx")
      placeContent.value = true
    }
    rule.waitForIdle()
    drawContent()

    val renderingParent = compositionTx.spans.single { it.operation == OP_PARENT_RENDER }
    val renderSpan = compositionTx.spans.single { it.operation == OP_RENDER }
    assertThat(renderingParent.parentSpanId).isEqualTo(compositionTx.spanContext.spanId)
    assertThat(renderSpan.parentSpanId).isEqualTo(renderingParent.spanContext.spanId)
    assertThat(renderSpan.spanContext.origin).isEqualTo(OP_TRACE_ORIGIN)
    assertThat(renderingTx.countSpans(OP_PARENT_RENDER)).isEqualTo(0)
    assertThat(renderingTx.countSpans(OP_RENDER)).isEqualTo(0)
  }

  @Test
  fun `an idle transaction hosting a traced composable finishes after the idle timeout`() {
    val tx =
      initSentryAndStartTransaction(
        "tx",
        configureTransactionOptions = { transactionOptions ->
          transactionOptions.idleTimeout = 1_000
          transactionOptions.isWaitForChildren = true
        },
      )

    rule.setContent {
      ProvideSentrySpan(tx) { SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) } }
    }
    tx.waitForSpanCount(OP_COMPOSE, 1)

    rule.waitUntil(timeoutMillis = 5_000) { tx.isFinished }
    assertThat(tx.status).isEqualTo(SpanStatus.OK)
    assertThat(tx.singleSpan(OP_PARENT_COMPOSITION).isFinished).isTrue()
  }

  // Navigation destinations composed before their lifecycle resumes during a back navigation, e.g.,
  // the screen Navigation 3 shows behind a back navigation before it pops the back stack
  // (getsentry/sentry-java#6848).

  @Test
  fun `a navigation destination composed during a back navigation records no spans under the current transaction before it resumes`() {
    val outgoingTx = initSentryAndStartTransaction("outgoing-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()

    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    assertThat(outgoingTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination composed with a transaction bound and no back navigation in progress records its spans under that transaction before it resumes`() {
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)

    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()
    rule.runOnUiThread { currentTx.finish() }
    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination composed with a transaction bound and no navigation event dispatcher records its spans under that transaction before it resumes`() {
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)

    rule.setContent { TracedDestination(destination, dispatcherOwner = null) }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination composed with a transaction bound during a forward navigation records its spans under that transaction before it resumes`() {
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    rule.runOnUiThread { backDispatcher.input.forwardStarted(NavigationEvent()) }

    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination composed with no transaction bound and no back navigation in progress records its spans under the transaction bound once it resumes`() {
    initSentryAndStartTransaction("cleared-tx")
    rule.runOnUiThread { Sentry.configureScope { it.clearTransaction() } }
    val navigationStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx =
        startBoundTransaction("destination-tx") { it.startTimestamp = navigationStart }
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination composed during a back navigation records its spans under the transaction current once it resumes if that transaction started by its first composition`() {
    val outgoingTx = initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      outgoingTx.finish()
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(outgoingTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records its spans under the transaction current once it resumes rather than the one current at its first composition when both are live`() {
    val outgoingTx = initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(outgoingTx.isFinished).isFalse()
    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(outgoingTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records its spans under a transaction bound right after its lifecycle resumes`() {
    val outgoingTx = initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction

    rule.runOnUiThread {
      destination.lifecycle.currentState = Lifecycle.State.RESUMED
      outgoingTx.finish()
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
    }
    rule.waitForIdle()

    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(outgoingTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records its spans under the transaction current at its first composition when the transaction current once it resumes started after that composition`() {
    val compositionTx = initSentryAndStartTransaction("composition-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread { laterTx = startBoundTransaction("later-tx") }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(compositionTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(laterTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records its render span under the same transaction as its composition span`() {
    val compositionTx = initSentryAndStartTransaction("composition-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread { laterTx = startBoundTransaction("later-tx") }
    drawContent()

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(compositionTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(laterTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records no spans when the transaction current once it resumes started after its first composition and the one current at that composition has finished`() {
    val compositionTx = initSentryAndStartTransaction("composition-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread {
      compositionTx.finish()
      laterTx = startBoundTransaction("later-tx")
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(laterTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
    assertThat(compositionTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination records its spans under the transaction current at its first composition when no transaction is bound once it resumes`() {
    val compositionTx = initSentryAndStartTransaction("composition-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    rule.runOnUiThread { Sentry.configureScope { it.clearTransaction() } }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(compositionTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination records no spans when no transaction is bound once it resumes and the one current at its first composition has finished`() {
    val compositionTx = initSentryAndStartTransaction("composition-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    drawContent()
    rule.runOnUiThread {
      compositionTx.finish()
      Sentry.configureScope { it.clearTransaction() }
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread {
      laterTx = startBoundTransaction("later-tx") { it.startTimestamp = backStart }
    }
    drawContent()
    rule.waitForIdle()

    assertThat(compositionTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
    assertThat(laterTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination that leaves the composition before it resumes records no spans`() {
    var showDestination by mutableStateOf(true)
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent {
      if (showDestination) {
        TracedDestination(destination)
      }
    }
    rule.waitForIdle()
    drawContent()

    rule.runOnIdle { showDestination = false }
    rule.waitForIdle()
    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination first drawn after it resumes records its render span under the transaction current when it resumed`() {
    initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination) }
    rule.waitForIdle()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
      destination.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    rule.waitForIdle()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread { laterTx = startBoundTransaction("later-tx") }

    drawContent()
    rule.waitForIdle()

    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(laterTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination that recomposes before it resumes records one composition span`() {
    var step by mutableStateOf(0)
    initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination, step = step) }
    rule.waitForIdle()
    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    rule.onNodeWithTag("traced-1").assertExists()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
    }

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(destinationTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(destinationTx.countSpans(OP_COMPOSE)).isEqualTo(1)
  }

  @Test
  fun `a navigation destination that recomposes under the transaction it resumed with records no new spans`() {
    var step by mutableStateOf(0)
    initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination, step = step) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
      destination.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    rule.waitForIdle()

    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    rule.onNodeWithTag("traced-1").assertExists()
    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination that recomposes under a transaction bound after it resumed records new spans under that transaction`() {
    var step by mutableStateOf(0)
    initSentryAndStartTransaction("outgoing-tx")
    val backStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent { TracedDestination(destination, step = step) }
    rule.waitForIdle()
    drawContent()
    lateinit var destinationTx: ITransaction
    rule.runOnUiThread {
      destinationTx = startBoundTransaction("destination-tx") { it.startTimestamp = backStart }
      destination.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    rule.waitForIdle()
    lateinit var laterTx: ITransaction
    rule.runOnUiThread {
      destinationTx.finish()
      laterTx = startBoundTransaction("later-tx")
    }

    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    drawContent()
    rule.waitForIdle()

    assertThat(destinationTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(laterTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a navigation destination that recorded spans and drops below resumed records no more spans`() {
    var step by mutableStateOf(0)
    val currentTx = initSentryAndStartTransaction("current-tx")
    val earlierStart = now()
    val destination = TestLifecycleOwner(Lifecycle.State.RESUMED)
    rule.setContent { TracedDestination(destination, step = step) }
    currentTx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    currentTx.waitForSpanCount(OP_RENDER, 1)
    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.STARTED }
    startBackNavigation()

    rule.runOnIdle { step = 1 }
    rule.waitForIdle()
    drawContent()
    lateinit var nextTx: ITransaction
    rule.runOnUiThread {
      nextTx = startBoundTransaction("next-tx") { it.startTimestamp = earlierStart }
      destination.lifecycle.currentState = Lifecycle.State.RESUMED
    }
    rule.waitForIdle()

    rule.onNodeWithTag("traced-1").assertExists()
    assertThat(currentTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
    assertThat(nextTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `a navigation destination that is already resumed records its spans under the current transaction`() {
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.RESUMED)
    startBackNavigation()

    rule.setContent { TracedDestination(destination) }
    currentTx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    currentTx.waitForSpanCount(OP_RENDER, 1)

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a provided owner span records spans while the composable's lifecycle is below resumed`() {
    val providedTx = initSentryAndStartTransaction("provided-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()

    rule.setContent { ProvideSentrySpan(providedTx) { TracedDestination(destination) } }
    providedTx.waitForSpanCount(OP_COMPOSE, 1)
    drawContent()
    providedTx.waitForSpanCount(OP_RENDER, 1)

    assertThat(providedTx.tracedSpanCounts()).isEqualTo(ONE_SPAN_EACH)
  }

  @Test
  fun `a provided no-op owner span records no spans once the composable's lifecycle resumes`() {
    val currentTx = initSentryAndStartTransaction("current-tx")
    val destination = TestLifecycleOwner(Lifecycle.State.STARTED)
    startBackNavigation()
    rule.setContent {
      ProvideSentrySpan(NoOpSpan.getInstance()) { TracedDestination(destination) }
    }
    rule.waitForIdle()
    drawContent()

    rule.runOnUiThread { destination.lifecycle.currentState = Lifecycle.State.RESUMED }
    rule.waitForIdle()

    assertThat(currentTx.tracedSpanCounts()).isEqualTo(NO_SPANS)
  }

  @Test
  fun `content of an Activity below resumed records spans under the current transaction without waiting`() {
    var showContent by mutableStateOf(false)
    val currentTx = initSentryAndStartTransaction("current-tx")
    startBackNavigation()
    rule.setContent {
      CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides backDispatcher) {
        if (showContent) {
          SentryTraced(tag = "product_info") { Box(Modifier.size(1.dp)) }
        }
      }
    }
    rule.waitForIdle()
    rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)

    rule.runOnIdle { showContent = true }
    rule.waitForIdle()

    rule.runOnUiThread {
      assertThat(rule.activity.lifecycle.currentState).isEqualTo(Lifecycle.State.STARTED)
    }
    assertThat(currentTx.countSpans(OP_PARENT_COMPOSITION)).isEqualTo(1)
    assertThat(currentTx.countSpans(OP_COMPOSE)).isEqualTo(1)
  }

  private fun initSentryAndStartTransaction(
    name: String,
    configureTransactionOptions: (TransactionOptions) -> Unit = {},
    configureOptions: (SentryOptions) -> Unit = {},
  ): ITransaction {
    lateinit var tx: ITransaction
    rule.runOnUiThread {
      Sentry.init(
        { options: SentryOptions ->
          options.dsn = "https://key@sentry.io/proj"
          options.tracesSampleRate = 1.0
          configureOptions(options)
        },
        true,
      )
      tx = startBoundTransaction(name, configureTransactionOptions)
      var boundTransaction: ITransaction? = null
      Sentry.configureScope { boundTransaction = it.transaction }
      assertThat(boundTransaction).isSameInstanceAs(tx)
    }
    return tx
  }

  private fun startBoundTransaction(
    name: String,
    configureTransactionOptions: (TransactionOptions) -> Unit = {},
  ): ITransaction {
    val transactionOptions =
      TransactionOptions().apply {
        isBindToScope = true
        configureTransactionOptions(this)
      }
    val transaction = Sentry.startTransaction(name, "test", transactionOptions)
    Sentry.configureScope { it.setTransaction(transaction) }
    return transaction
  }

  private fun now(): SentryDate = Sentry.getCurrentScopes().options.dateProvider.now()

  /** A [SentryTraced] composable whose `LocalLifecycleOwner` is a navigation destination's. */
  // The deprecated LocalLifecycleOwner is the one SentryTraced reads.
  @Suppress("DEPRECATION")
  @Composable
  private fun TracedDestination(
    destination: LifecycleOwner,
    step: Int = 0,
    dispatcherOwner: NavigationEventDispatcherOwner? = backDispatcher,
  ) {
    CompositionLocalProvider(LocalLifecycleOwner provides destination) {
      if (dispatcherOwner == null) {
        TracedContent(step)
      } else {
        CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides dispatcherOwner) {
          TracedContent(step)
        }
      }
    }
  }

  @Composable
  private fun TracedContent(step: Int) {
    SentryTraced(tag = "destination", modifier = Modifier.testTag("traced-$step")) {
      Box(Modifier.size(1.dp))
    }
  }

  /** Starts a back navigation on [backDispatcher], which stays in progress. */
  private fun startBackNavigation() {
    rule.runOnUiThread { backDispatcher.input.backStarted(NavigationEvent()) }
  }

  /** Stands in for the lifecycle a navigation library gives a destination. */
  private class TestLifecycleOwner(initialState: Lifecycle.State) : LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply { currentState = initialState }
  }

  private data class TracedSpanCounts(
    val compositions: Int,
    val compositionBuckets: Int,
    val renders: Int,
    val renderBuckets: Int,
  )

  private fun ITransaction.tracedSpanCounts(): TracedSpanCounts =
    TracedSpanCounts(
      compositions = countSpans(OP_COMPOSE),
      compositionBuckets = countSpans(OP_PARENT_COMPOSITION),
      renders = countSpans(OP_RENDER),
      renderBuckets = countSpans(OP_PARENT_RENDER),
    )

  private fun ITransaction.waitForSpanCount(operation: String, count: Int) {
    rule.waitUntil(timeoutMillis = 5_000) { countSpans(operation) >= count }
  }

  private fun ITransaction.countSpans(operation: String): Int = spans.count {
    it.operation == operation
  }

  private fun ITransaction.singleSpan(operation: String): ISpan = spans.single {
    it.operation == operation
  }

  private fun drawContent() {
    rule.runOnUiThread {
      val rootView = rule.activity.findViewById<View>(android.R.id.content)
      val bitmap =
        Bitmap.createBitmap(
          rootView.width.coerceAtLeast(1),
          rootView.height.coerceAtLeast(1),
          Bitmap.Config.ARGB_8888,
        )
      try {
        rootView.draw(Canvas(bitmap))
      } finally {
        bitmap.recycle()
      }
    }
  }

  private companion object {
    private const val OP_PARENT_COMPOSITION = "ui.compose.composition"
    private const val OP_COMPOSE = "ui.compose"
    private const val OP_PARENT_RENDER = "ui.compose.rendering"
    private const val OP_RENDER = "ui.render"
    private const val OP_TRACE_ORIGIN = "auto.ui.jetpack_compose"

    private val NO_SPANS =
      TracedSpanCounts(compositions = 0, compositionBuckets = 0, renders = 0, renderBuckets = 0)
    private val ONE_SPAN_EACH =
      TracedSpanCounts(compositions = 1, compositionBuckets = 1, renders = 1, renderBuckets = 1)
  }
}
