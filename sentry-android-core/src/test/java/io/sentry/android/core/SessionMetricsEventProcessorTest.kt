package io.sentry.android.core

import android.content.Context
import android.os.Build
import android.telephony.TelephonyManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.Hint
import io.sentry.SentryAttributeType
import io.sentry.SentryLogEventAttributeValue
import io.sentry.SentryMetricsEvent
import io.sentry.protocol.SentryId
import kotlin.test.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(AndroidJUnit4::class)
class SessionMetricsEventProcessorTest {
  private val telephonyManager = mock<TelephonyManager>()
  private val context =
    mock<Context>().also {
      whenever(it.applicationContext).thenReturn(it)
      whenever(it.getSystemService(Context.TELEPHONY_SERVICE)).thenReturn(telephonyManager)
    }
  private val options = SentryAndroidOptions().apply { dataCollection.setUserInfo(true) }
  private val sut = SessionMetricsEventProcessor(context, options)

  @Test
  fun `adds os and network country to session metrics`() {
    whenever(telephonyManager.networkCountryIso).thenReturn("us")

    val metric = sut.process(sessionMetric(), Hint())

    assertThat(metric.attribute("os")).isEqualTo("Android ${Build.VERSION.RELEASE}")
    assertThat(metric.attribute("geo.country_code")).isEqualTo("US")
  }

  @Test
  fun `leaves other metrics unchanged`() {
    val metric = sut.process(metric(), Hint())

    assertThat(metric.attributes).isNull()
  }

  @Test
  fun `does not read the network country when user info is not collected`() {
    options.dataCollection.setUserInfo(false)

    val metric = sut.process(sessionMetric(), Hint())

    verify(telephonyManager, never()).networkCountryIso
    assertThat(metric.attributes).doesNotContainKey("geo.country_code")
    assertThat(metric.attributes).containsKey("os")
  }

  @Test
  fun `keeps the country of the user`() {
    whenever(telephonyManager.networkCountryIso).thenReturn("us")

    val metric = sut.process(sessionMetric().with("geo.country_code", "DE"), Hint())

    assertThat(metric.attribute("geo.country_code")).isEqualTo("DE")
  }

  @Test
  fun `sends no country when the device has no mobile network`() {
    whenever(telephonyManager.networkCountryIso).thenReturn("")

    val metric = sut.process(sessionMetric(), Hint())

    assertThat(metric.attributes).doesNotContainKey("geo.country_code")
  }

  @Test
  fun `sends no country when telephony throws`() {
    whenever(telephonyManager.networkCountryIso).thenThrow(UnsupportedOperationException())

    val metric = sut.process(sessionMetric(), Hint())

    assertThat(metric.attributes).doesNotContainKey("geo.country_code")
  }

  private fun metric() = SentryMetricsEvent(SentryId(), 1.0, "session.started", "counter", 1.0)

  private fun sessionMetric() = metric().with("sentry.origin", "auto.session")

  private fun SentryMetricsEvent.with(key: String, value: String) = apply {
    setAttribute(key, SentryLogEventAttributeValue(SentryAttributeType.STRING, value))
  }

  private fun SentryMetricsEvent.attribute(key: String) = attributes!![key]?.value
}
