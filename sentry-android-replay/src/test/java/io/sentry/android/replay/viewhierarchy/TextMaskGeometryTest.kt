package io.sentry.android.replay.viewhierarchy

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.sentry.NoOpLogger
import io.sentry.SentryOptions
import io.sentry.android.replay.util.ComposeTextLayout
import io.sentry.android.replay.util.MaskRenderer
import io.sentry.android.replay.util.traverse
import io.sentry.android.replay.viewhierarchy.ViewHierarchyNode.TextViewHierarchyNode
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every line of text that is on screen must lie inside a mask, wherever the text is scrolled. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextMaskGeometryTest {

  private val sensitiveText =
    "Hi\nOk\nYo\nHey\nSSN 078-05-1120 PIN 4321\nIBAN DE89 3704 0044 0532\nBye\nSSN 078-05-1120 PIN 4321"

  @BeforeTest
  fun setup() {
    System.setProperty("robolectric.areWindowsMarkedVisible", "true")
    System.setProperty("robolectric.pixelCopyRenderMode", "hardware")
  }

  @Test
  fun `masks cover lines of a TextView that is not scrolled`() {
    val textView = setUpScrollView(scrollBy = 0)

    assertLinesCovered(textView)
  }

  @Test
  fun `masks cover lines of a TextView clipped by a scrolled ScrollView`() {
    val textView = setUpScrollView(scrollBy = 150)

    assertLinesCovered(textView)
  }

  @Test
  fun `masks cover lines of a TextView that scrolls its own content`() {
    lateinit var textView: TextView
    setUpActivity { activity ->
      textView =
        EditText(activity).apply {
          setText(sensitiveText)
          textSize = 20f
          maxLines = 3
          setHorizontallyScrolling(false)
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
      textView
    }
    textView.scrollTo(0, textView.layout.height - textView.height)
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(textView.scrollY).isGreaterThan(0)

    assertLinesCovered(textView)
  }

  @Test
  fun `masks the whole EditText when it shows a hint`() {
    val node = setUpEditText(text = "", hint = "your.email@example.org")

    assertThat(node.renderMasks()).containsExactly(node.visibleRect)
  }

  @Test
  fun `masks only the text of an EditText with a hint once text is entered`() {
    val node = setUpEditText(text = "Jane", hint = "your.email@example.org")

    val mask = node.renderMasks().single()
    assertThat(mask.width()).isGreaterThan(0)
    assertThat(mask.width()).isLessThan(node.visibleRect!!.width())
  }

  @Test
  fun `masks cover a centred single-line EditText`() {
    lateinit var textView: TextView
    setUpActivity { activity ->
      textView =
        EditText(activity).apply {
          inputType = InputType.TYPE_CLASS_NUMBER
          gravity = Gravity.CENTER
          setText("482913")
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
      textView
    }
    assertThat(textView.scrollX).isGreaterThan(0)

    assertLinesCovered(textView)
  }

  @Test
  fun `masks cover a centred single-line ellipsized TextView`() {
    lateinit var textView: TextView
    setUpActivity { activity ->
      textView =
        TextView(activity).apply {
          setText("$sensitiveText $sensitiveText".replace('\n', ' '))
          isSingleLine = true
          ellipsize = TextUtils.TruncateAt.END
          gravity = Gravity.CENTER
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
      textView
    }

    assertLinesCovered(textView)
  }

  @Test
  fun `masks cover lines of a rotated TextView`() {
    lateinit var textView: TextView
    setUpActivity { activity ->
      textView =
        TextView(activity).apply {
          setText(sensitiveText)
          rotation = 90f
          layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }
      textView
    }
    val node =
      ViewHierarchyNode.fromView(textView, null, 0, SentryOptions().sessionReplay)
        as TextViewHierarchyNode

    assertThat(node.renderMasks()).containsExactly(node.visibleRect)
  }

  @Test
  fun `masks cover lines of a scaled TextView`() {
    lateinit var textView: TextView
    setUpActivity { activity ->
      textView =
        TextView(activity).apply {
          setText(sensitiveText)
          textSize = 12f
          pivotX = 0f
          pivotY = 0f
          scaleX = 1.8f
          scaleY = 1.8f
          layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }
      textView
    }

    assertLinesCovered(textView)
  }

  @Test
  fun `masks cover lines of a Compose Text in a scrolled Column`() {
    val scrollState = ScrollState(250)
    lateinit var coordinates: LayoutCoordinates
    lateinit var textLayout: TextLayoutResult
    val activity = buildActivity(ComponentActivity::class.java).setup().get()
    activity.setContent {
      val spacerHeight = with(LocalDensity.current) { 100.toDp() }
      val viewportHeight = with(LocalDensity.current) { 300.toDp() }
      Column(Modifier.height(viewportHeight).verticalScroll(scrollState)) {
        Spacer(Modifier.size(spacerHeight))
        BasicText(
          sensitiveText,
          style = TextStyle(fontSize = 20.sp),
          onTextLayout = { textLayout = it },
          modifier = Modifier.onGloballyPositioned { coordinates = it },
        )
        Spacer(Modifier.size(viewportHeight))
      }
    }
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(scrollState.value).isEqualTo(250)

    val clip = coordinates.boundsInWindow()
    val expectedLines =
      (0 until textLayout.lineCount).map { line ->
        val topLeft =
          coordinates.localToWindow(
            Offset(textLayout.getLineLeft(line), textLayout.getLineTop(line)),
          )
        val bottomRight =
          coordinates.localToWindow(
            Offset(textLayout.getLineRight(line), textLayout.getLineBottom(line)),
          )
        RectF(topLeft.x, topLeft.y, bottomRight.x, bottomRight.y)
      }
    val textNode = activity.textNodes().single { it.layout is ComposeTextLayout }

    assertCovered(
      expectedLines,
      RectF(clip.left, clip.top, clip.right, clip.bottom),
      textNode.renderMasks(),
    )
  }

  @Test
  fun `masks cover the drawn pixels of a centred Compose Text`() {
    assertDrawnTextCovered(TextAlign.Center)
  }

  @Test
  fun `masks cover the drawn pixels of an end-aligned Compose Text`() {
    assertDrawnTextCovered(TextAlign.End)
  }

  private fun assertDrawnTextCovered(textAlign: TextAlign) {
    val activity = buildActivity(ComponentActivity::class.java).setup().get()
    activity.setContent {
      BasicText(sensitiveText, style = TextStyle(fontSize = 20.sp, textAlign = textAlign))
    }
    shadowOf(Looper.getMainLooper()).idle()
    val decorView = activity.window.decorView
    val screen = Bitmap.createBitmap(decorView.width, decorView.height, Bitmap.Config.ARGB_8888)
    screen.eraseColor(Color.WHITE)
    decorView.draw(Canvas(screen))

    val textNode = activity.textNodes().single { it.layout is ComposeTextLayout }
    val masks = textNode.renderMasks()
    val bounds = textNode.visibleRect!!
    val drawn =
      (bounds.top until bounds.bottom).flatMap { y ->
        (bounds.left until bounds.right)
          .filter { x -> Color.luminance(screen.getPixel(x, y)) < 0.2f }
          .map { x -> Point(x, y) }
      }

    assertThat(drawn).isNotEmpty()
    assertThat(drawn.filter { point -> masks.none { it.contains(point.x, point.y) } }).isEmpty()
  }

  private fun setUpEditText(text: String, hint: String): TextViewHierarchyNode {
    lateinit var editText: EditText
    setUpActivity { activity ->
      editText =
        EditText(activity).apply {
          setText(text)
          setHint(hint)
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
      editText
    }
    return ViewHierarchyNode.fromView(editText, null, 0, SentryOptions().sessionReplay)
      as TextViewHierarchyNode
  }

  private fun setUpScrollView(scrollBy: Int): TextView {
    lateinit var textView: TextView
    lateinit var scrollView: ScrollView
    setUpActivity { activity ->
      textView =
        TextView(activity).apply {
          setText(sensitiveText)
          textSize = 20f
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
      scrollView =
        ScrollView(activity).apply {
          addView(
            FrameLayout(activity).apply {
              addView(View(activity), FrameLayout.LayoutParams(MATCH_PARENT, 100))
              addView(
                textView,
                FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = 100 },
              )
              addView(
                View(activity),
                FrameLayout.LayoutParams(MATCH_PARENT, 2000).apply { topMargin = 100 },
              )
            },
          )
          layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, 300)
        }
      scrollView
    }
    scrollView.scrollTo(0, scrollBy)
    shadowOf(Looper.getMainLooper()).idle()
    assertThat(scrollView.scrollY).isEqualTo(scrollBy)
    return textView
  }

  private fun setUpActivity(content: (Activity) -> View) {
    val activity = buildActivity(Activity::class.java).setup().get()
    activity.setContentView(FrameLayout(activity).apply { addView(content(activity)) })
    shadowOf(Looper.getMainLooper()).idle()
  }

  private fun assertLinesCovered(textView: TextView) {
    val location = IntArray(2)
    textView.getLocationInWindow(location)
    val originX = textView.totalPaddingLeft - textView.scrollX
    val originY = textView.totalPaddingTop - textView.scrollY
    val layout = textView.layout
    val expectedLines =
      (0 until layout.lineCount).map { line ->
        RectF(
          location[0] + textView.scaleX * (originX + layout.getLineLeft(line)),
          location[1] + textView.scaleY * (originY + layout.getLineTop(line)),
          location[0] + textView.scaleX * (originX + layout.getLineRight(line)),
          location[1] + textView.scaleY * (originY + layout.getLineBottom(line)),
        )
      }
    val clip = Rect()
    textView.getGlobalVisibleRect(clip)
    val textNode =
      ViewHierarchyNode.fromView(textView, null, 0, SentryOptions().sessionReplay)
        as TextViewHierarchyNode

    assertCovered(expectedLines, RectF(clip), textNode.renderMasks())
  }

  private fun assertCovered(expectedLines: List<RectF>, clip: RectF, masks: List<Rect>) {
    val visibleLines = expectedLines.mapNotNull { line ->
      val visible = RectF(line)
      if (!visible.intersect(clip)) return@mapNotNull null
      // round inwards: a line is covered if its whole pixels are inside a mask
      Rect(
          ceil(visible.left).toInt(),
          ceil(visible.top).toInt(),
          floor(visible.right).toInt(),
          floor(visible.bottom).toInt(),
        )
        .takeIf { !it.isEmpty }
    }
    assertThat(visibleLines).isNotEmpty()
    for (line in visibleLines) {
      assertWithMessage("line $line in masks $masks").that(masks.any { it.contains(line) }).isTrue()
    }
  }

  private fun Activity.textNodes(): List<TextViewHierarchyNode> {
    val options = SentryOptions().sessionReplay
    val decorView = window.decorView
    val root = ViewHierarchyNode.fromView(decorView, null, 0, options)
    decorView.traverse(root, options, NoOpLogger.getInstance())
    val nodes = mutableListOf<TextViewHierarchyNode>()
    root.traverse {
      if (it is TextViewHierarchyNode && it.shouldMask) nodes += it
      true
    }
    return nodes
  }

  private fun ViewHierarchyNode.renderMasks(): List<Rect> {
    val bitmap = Bitmap.createBitmap(2000, 3000, Bitmap.Config.ARGB_8888)
    return MaskRenderer().use { it.renderMasks(bitmap, this) }
  }
}
