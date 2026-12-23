@file:Suppress("DEPRECATION")

package io.sentry.compose

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.sentry.Sentry
import io.sentry.SentryFeedbackOptions
import io.sentry.SentryOptions
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [30])
class SentryUserFeedbackButtonTest {

  // Register ComponentActivity explicitly so Robolectric can launch createAndroidComposeRule.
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

  private val formHandler = mock<SentryFeedbackOptions.IFormHandler>()

  @After
  fun tearDown() {
    Sentry.close()
  }

  @Test
  fun `displays a clickable button with the default text`() {
    rule.setContent { SentryUserFeedbackButton() }

    rule.onNodeWithText("Report a Bug").assertIsDisplayed().assertHasClickAction()
  }

  @Test
  fun `displays the provided text in place of the default text`() {
    rule.setContent { SentryUserFeedbackButton(text = "Send feedback") }

    rule.onNodeWithText("Send feedback").assertIsDisplayed()
    rule.onNodeWithText("Report a Bug").assertDoesNotExist()
  }

  @Test
  fun `applies the provided modifier to the button`() {
    rule.setContent { SentryUserFeedbackButton(modifier = Modifier.testTag("feedback")) }

    rule.onNodeWithTag("feedback").assertTextEquals("Report a Bug").assertHasClickAction()
  }

  @Test
  fun `clicking the button shows the feedback form with the provided configurator`() {
    val configurator = SentryFeedbackOptions.OptionsConfigurator {}
    initSentry()
    rule.setContent { SentryUserFeedbackButton(configurator = configurator) }

    rule.onNodeWithText("Report a Bug").performClick()

    verify(formHandler).showForm(null, configurator)
  }

  @Test
  fun `clicking the button shows the feedback form when no configurator is provided`() {
    initSentry()
    rule.setContent { SentryUserFeedbackButton() }

    rule.onNodeWithText("Report a Bug").performClick()

    verify(formHandler).showForm(null, null)
  }

  private fun initSentry() {
    Sentry.init(
      { options: SentryOptions ->
        options.dsn = "https://key@sentry.io/proj"
        options.feedbackOptions.setFormHandler(formHandler)
      },
      true,
    )
  }
}
