package io.sentry.spring.jakarta

import io.sentry.CheckIn
import io.sentry.CheckInStatus
import io.sentry.IScopes
import io.sentry.ISentryLifecycleToken
import io.sentry.MonitorConfig
import io.sentry.Sentry
import io.sentry.SentryOptions
import io.sentry.protocol.SentryId
import io.sentry.spring.jakarta.checkin.SentryCheckIn
import io.sentry.spring.jakarta.checkin.SentryCheckInAdviceConfiguration
import io.sentry.spring.jakarta.checkin.SentryCheckInPointcutConfiguration
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.jupiter.api.assertThrows
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.EnableAspectJAutoProxy
import org.springframework.context.annotation.Import
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.annotation.Schedules
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import org.springframework.test.context.junit4.SpringRunner
import org.springframework.util.StringValueResolver

@RunWith(SpringRunner::class)
@SpringJUnitConfig(SentryCheckInAdviceTest.Config::class)
@TestPropertySource(
  properties =
    [
      "my.cron.slug = mypropertycronslug",
      "my.cron.schedule = 0 30 2 * * *",
      "my.cron.zone = America/New_York",
      "my.cron.empty.zone = ",
    ],
)
class SentryCheckInAdviceTest {

  @Autowired lateinit var sampleService: SampleService

  @Autowired lateinit var sampleServiceNoSlug: SampleServiceNoSlug

  @Autowired lateinit var sampleServiceHeartbeat: SampleServiceHeartbeat

  @Autowired lateinit var sampleServiceSpringProperties: SampleServiceSpringProperties

  @Autowired lateinit var sampleServiceScheduled: SampleServiceScheduled

  @Autowired lateinit var sampleServiceInheritedSchedule: SampleServiceInheritedSchedule

  @Autowired lateinit var scopes: IScopes

  val lifecycleToken = mock<ISentryLifecycleToken>()

  @BeforeTest
  fun setup() {
    reset(scopes)
    whenever(scopes.options).thenReturn(SentryOptions())
    whenever(scopes.forkedScopes(any())).thenReturn(scopes)
    whenever(scopes.makeCurrent()).thenReturn(lifecycleToken)
  }

  @Test
  fun `when method is annotated with @SentryCheckIn, every method call creates two check-ins`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleService.hello()
    assertEquals(1, result)
    assertEquals(2, checkInCaptor.allValues.size)

    val inProgressCheckIn = checkInCaptor.firstValue
    assertEquals("monitor_slug_1", inProgressCheckIn.monitorSlug)
    assertEquals(CheckInStatus.IN_PROGRESS.apiName(), inProgressCheckIn.status)
    assertNull(inProgressCheckIn.monitorConfig)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("monitor_slug_1", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.OK.apiName(), doneCheckIn.status)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes, times(2)).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when method is annotated with @SentryCheckIn, every method call creates two check-ins error`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    assertThrows<RuntimeException> { sampleService.oops() }
    assertEquals(2, checkInCaptor.allValues.size)

    val inProgressCheckIn = checkInCaptor.firstValue
    assertEquals("monitor_slug_1e", inProgressCheckIn.monitorSlug)
    assertEquals(CheckInStatus.IN_PROGRESS.apiName(), inProgressCheckIn.status)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("monitor_slug_1e", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.ERROR.apiName(), doneCheckIn.status)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes, times(2)).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when method is annotated with @SentryCheckIn and heartbeat only, every method call creates only one check-in at the end`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleServiceHeartbeat.hello()
    assertEquals(1, result)
    assertEquals(1, checkInCaptor.allValues.size)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("monitor_slug_2", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.OK.apiName(), doneCheckIn.status)
    assertNotNull(doneCheckIn.duration)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when method is annotated with @SentryCheckIn and heartbeat only, every method call creates only one check-in at the end with error`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    assertThrows<RuntimeException> { sampleServiceHeartbeat.oops() }
    assertEquals(1, checkInCaptor.allValues.size)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("monitor_slug_2e", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.ERROR.apiName(), doneCheckIn.status)
    assertNotNull(doneCheckIn.duration)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when method is annotated with @SentryCheckIn but slug is missing, does not create check-in`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleServiceNoSlug.hello()
    assertEquals(1, result)
    assertEquals(0, checkInCaptor.allValues.size)

    verify(scopes, never()).forkedScopes(any())
    verify(scopes, never()).makeCurrent()
    verify(scopes, never()).captureCheckIn(any())
    verify(lifecycleToken, never()).close()
  }

  @Test
  fun `when @SentryCheckIn is passed a spring property it is resolved correctly`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleServiceSpringProperties.hello()
    assertEquals(1, result)
    assertEquals(1, checkInCaptor.allValues.size)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("mypropertycronslug", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.OK.apiName(), doneCheckIn.status)
    assertNotNull(doneCheckIn.duration)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when @SentryCheckIn is passed a spring property that does not exist, raw value is used`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleServiceSpringProperties.helloUnresolvedProperty()
    assertEquals(1, result)
    assertEquals(1, checkInCaptor.allValues.size)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("\${my.cron.unresolved.property}", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.OK.apiName(), doneCheckIn.status)
    assertNotNull(doneCheckIn.duration)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `when @SentryCheckIn is passed a spring property that causes an exception, raw value is used`() {
    val checkInId = SentryId()
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(checkInId)
    val result = sampleServiceSpringProperties.helloExceptionProperty()
    assertEquals(1, result)
    assertEquals(1, checkInCaptor.allValues.size)

    val doneCheckIn = checkInCaptor.lastValue
    assertEquals("\${my.cron.exception.property}", doneCheckIn.monitorSlug)
    assertEquals(CheckInStatus.OK.apiName(), doneCheckIn.status)
    assertNotNull(doneCheckIn.duration)

    val order = inOrder(scopes, lifecycleToken)
    order.verify(scopes).forkedScopes(any())
    order.verify(scopes).makeCurrent()
    order.verify(scopes).captureCheckIn(any())
    order.verify(lifecycleToken).close()
  }

  @Test
  fun `cron with zone is sent as crontab monitor config`() {
    val config = inProgressMonitorConfig { sampleServiceScheduled.cronWithZone() }
    assertNotNull(config)
    assertEquals("crontab", config.schedule.type)
    assertEquals("15 10 * * 1-5", config.schedule.value)
    assertNull(config.schedule.unit)
    assertEquals("Europe/Vienna", config.timezone)
  }

  @Test
  fun `cron without zone is sent in the JVM default zone`() {
    val defaultTimeZone = TimeZone.getDefault()
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
    try {
      val config = inProgressMonitorConfig { sampleServiceScheduled.cron() }
      assertEquals("0 2 * * *", config?.schedule?.value)
      assertEquals("Asia/Tokyo", config?.timezone)
    } finally {
      TimeZone.setDefault(defaultTimeZone)
    }
  }

  @Test
  fun `cron and zone placeholders are resolved`() {
    val config = inProgressMonitorConfig { sampleServiceScheduled.cronFromProperties() }
    assertEquals("30 2 * * *", config?.schedule?.value)
    assertEquals("America/New_York", config?.timezone)
  }

  @Test
  fun `fixed rate with time unit is sent as interval monitor config`() {
    val config = inProgressMonitorConfig { sampleServiceScheduled.fixedRateHours() }
    assertNotNull(config)
    assertEquals("interval", config.schedule.type)
    assertEquals("2", config.schedule.value)
    assertEquals("hour", config.schedule.unit)
  }

  @Test
  fun `ISO-8601 fixed rate string is sent as interval monitor config`() {
    val config = inProgressMonitorConfig { sampleServiceScheduled.fixedRateIso() }
    assertEquals("10", config?.schedule?.value)
    assertEquals("minute", config?.schedule?.unit)
  }

  @Test
  fun `simple duration fixed rate string is sent as interval monitor config`() {
    val config = inProgressMonitorConfig { sampleServiceScheduled.fixedRateSimpleDuration() }
    assertEquals("interval", config?.schedule?.type)
    assertEquals("5", config?.schedule?.value)
    assertEquals("minute", config?.schedule?.unit)
  }

  @Test
  fun `fixed delay sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.fixedDelay() })
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.fixedDelayIso() })
  }

  @Test
  fun `disabled cron sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.disabledCron() })
  }

  @Test
  fun `zone placeholder resolving to empty uses the JVM default zone`() {
    val defaultTimeZone = TimeZone.getDefault()
    TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
    try {
      val config = inProgressMonitorConfig { sampleServiceScheduled.cronWithEmptyZone() }
      assertEquals("0 3 * * *", config?.schedule?.value)
      assertEquals("Asia/Tokyo", config?.timezone)
    } finally {
      TimeZone.setDefault(defaultTimeZone)
    }
  }

  @Test
  fun `cron zone overrides the default timezone from options`() {
    val options =
      SentryOptions().apply {
        cron = SentryOptions.Cron().apply { defaultTimezone = "Europe/Berlin" }
      }
    whenever(scopes.options).thenReturn(options)
    val config = inProgressMonitorConfig { sampleServiceScheduled.cronWithZoneAndDefaults() }
    assertEquals("Europe/Vienna", config?.timezone)
  }

  @Test
  fun `unresolvable cron placeholder sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.unresolvableCron() })
  }

  @Test
  fun `exception while deriving monitor config sends no monitor config and runs the job`() {
    var result = 0
    assertNull(inProgressMonitorConfig { result = sampleServiceScheduled.derivationThrows() })
    assertEquals(1, result)
  }

  @Test
  fun `monitor config is derived once per method`() {
    val first = inProgressMonitorConfig { sampleServiceScheduled.fixedRateHours() }
    val second = inProgressMonitorConfig { sampleServiceScheduled.fixedRateHours() }
    assertNotNull(first)
    assertSame(first, second)
  }

  @Test
  fun `multiple schedules send no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.multipleSchedules() })
  }

  @Test
  fun `schedules container sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.schedulesContainer() })
  }

  @Test
  fun `upsertMonitorConfig false sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceScheduled.upsertDisabled() })
  }

  @Test
  fun `upsertMonitorConfig defaults to true`() {
    assertNotNull(inProgressMonitorConfig { sampleServiceScheduled.upsertDefault() })
  }

  @Test
  fun `@Scheduled on an overridden parent method sends no monitor config`() {
    assertNull(inProgressMonitorConfig { sampleServiceInheritedSchedule.job() })
  }

  @Test
  fun `heartbeat with @Scheduled sends a single check-in without monitor config`() {
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(SentryId())
    sampleServiceScheduled.heartbeat()
    assertEquals(1, checkInCaptor.allValues.size)
    assertEquals(CheckInStatus.OK.apiName(), checkInCaptor.firstValue.status)
    assertNull(checkInCaptor.firstValue.monitorConfig)
  }

  private fun inProgressMonitorConfig(block: () -> Unit): MonitorConfig? {
    val checkInCaptor = argumentCaptor<CheckIn>()
    whenever(scopes.captureCheckIn(checkInCaptor.capture())).thenReturn(SentryId())
    block()
    assertEquals(2, checkInCaptor.allValues.size)
    assertEquals(CheckInStatus.IN_PROGRESS.apiName(), checkInCaptor.firstValue.status)
    assertNull(checkInCaptor.lastValue.monitorConfig)
    return checkInCaptor.firstValue.monitorConfig
  }

  @Configuration
  @EnableAspectJAutoProxy(proxyTargetClass = true)
  @Import(SentryCheckInAdviceConfiguration::class, SentryCheckInPointcutConfiguration::class)
  open class Config {

    @Bean open fun sampleService() = SampleService()

    @Bean open fun sampleServiceNoSlug() = SampleServiceNoSlug()

    @Bean open fun sampleServiceHeartbeat() = SampleServiceHeartbeat()

    @Bean open fun sampleServiceSpringProperties() = SampleServiceSpringProperties()

    @Bean open fun sampleServiceScheduled() = SampleServiceScheduled()

    @Bean open fun sampleServiceInheritedSchedule() = SampleServiceInheritedSchedule()

    @Bean
    open fun scopes(): IScopes {
      val scopes = mock<IScopes>()
      Sentry.setCurrentScopes(scopes)
      return scopes
    }

    companion object {
      @Bean
      @JvmStatic
      fun propertySourcesPlaceholderConfigurer() = MyPropertyPlaceholderConfigurer()
    }
  }

  open class SampleService {

    @SentryCheckIn("monitor_slug_1") open fun hello() = 1

    @SentryCheckIn("monitor_slug_1e")
    open fun oops() {
      throw RuntimeException("thrown on purpose")
    }
  }

  open class SampleServiceNoSlug {

    @SentryCheckIn open fun hello() = 1
  }

  open class SampleServiceHeartbeat {

    @SentryCheckIn(monitorSlug = "monitor_slug_2", heartbeat = true) open fun hello() = 1

    @SentryCheckIn(monitorSlug = "monitor_slug_2e", heartbeat = true)
    open fun oops() {
      throw RuntimeException("thrown on purpose")
    }
  }

  open class SampleServiceSpringProperties {

    @SentryCheckIn("\${my.cron.slug}", heartbeat = true) open fun hello() = 1

    @SentryCheckIn("\${my.cron.unresolved.property}", heartbeat = true)
    open fun helloUnresolvedProperty() = 1

    @SentryCheckIn("\${my.cron.exception.property}", heartbeat = true)
    open fun helloExceptionProperty() = 1
  }

  open class SampleServiceScheduled {

    @SentryCheckIn("cron_zone", upsertMonitorConfig = true)
    @Scheduled(cron = "0 15 10 * * MON-FRI", zone = "Europe/Vienna")
    open fun cronWithZone() {}

    @SentryCheckIn("cron", upsertMonitorConfig = true)
    @Scheduled(cron = "0 0 2 * * *")
    open fun cron() {}

    @SentryCheckIn("cron_properties", upsertMonitorConfig = true)
    @Scheduled(cron = "\${my.cron.schedule}", zone = "\${my.cron.zone}")
    open fun cronFromProperties() {}

    @SentryCheckIn("fixed_rate_hours", upsertMonitorConfig = true)
    @Scheduled(fixedRate = 2, timeUnit = TimeUnit.HOURS)
    open fun fixedRateHours() {}

    @SentryCheckIn("fixed_rate_iso", upsertMonitorConfig = true)
    @Scheduled(fixedRateString = "PT10M")
    open fun fixedRateIso() {}

    @SentryCheckIn("fixed_rate_simple", upsertMonitorConfig = true)
    @Scheduled(fixedRateString = "5m")
    open fun fixedRateSimpleDuration() {}

    @SentryCheckIn("fixed_delay", upsertMonitorConfig = true)
    @Scheduled(fixedDelay = 300_000)
    open fun fixedDelay() {}

    @SentryCheckIn("fixed_delay_iso", upsertMonitorConfig = true)
    @Scheduled(fixedDelayString = "PT10M")
    open fun fixedDelayIso() {}

    @SentryCheckIn("disabled_cron", upsertMonitorConfig = true)
    @Scheduled(cron = "-")
    open fun disabledCron() {}

    @SentryCheckIn("cron_empty_zone", upsertMonitorConfig = true)
    @Scheduled(cron = "0 0 3 * * *", zone = "\${my.cron.empty.zone}")
    open fun cronWithEmptyZone() {}

    @SentryCheckIn("cron_zone_defaults", upsertMonitorConfig = true)
    @Scheduled(cron = "0 0 4 * * *", zone = "Europe/Vienna")
    open fun cronWithZoneAndDefaults() {}

    @SentryCheckIn("schedules_container", upsertMonitorConfig = true)
    @Schedules(Scheduled(cron = "0 0 1 * * *"), Scheduled(cron = "0 0 13 * * *"))
    open fun schedulesContainer() {}

    @SentryCheckIn("unresolvable_cron", upsertMonitorConfig = true)
    @Scheduled(cron = "\${my.cron.missing}")
    open fun unresolvableCron() {}

    @SentryCheckIn("derivation_throws", upsertMonitorConfig = true)
    @Scheduled(cron = "\${my.cron.exception.property}")
    open fun derivationThrows() = 1

    @SentryCheckIn("multiple", upsertMonitorConfig = true)
    @Scheduled(cron = "0 0 1 * * *")
    @Scheduled(cron = "0 0 13 * * *")
    open fun multipleSchedules() {}

    @SentryCheckIn("upsert_disabled", upsertMonitorConfig = false)
    @Scheduled(cron = "0 0 1 * * *")
    open fun upsertDisabled() {}

    @SentryCheckIn("upsert_default") @Scheduled(cron = "0 0 1 * * *") open fun upsertDefault() {}

    @SentryCheckIn("heartbeat", heartbeat = true, upsertMonitorConfig = true)
    @Scheduled(cron = "0 0 1 * * *")
    open fun heartbeat() {}
  }

  open class ScheduledParent {
    @Scheduled(cron = "0 0 1 * * *") open fun job() {}
  }

  open class SampleServiceInheritedSchedule : ScheduledParent() {
    @SentryCheckIn("inherited", upsertMonitorConfig = true) override fun job() {}
  }

  class MyPropertyPlaceholderConfigurer : PropertySourcesPlaceholderConfigurer() {

    override fun doProcessProperties(
      beanFactoryToProcess: ConfigurableListableBeanFactory,
      valueResolver: StringValueResolver,
    ) {
      val wrappedResolver = StringValueResolver { strVal: String ->
        if ("\${my.cron.exception.property}".equals(strVal)) {
          throw IllegalArgumentException("Cannot resolve property: $strVal")
        } else {
          valueResolver.resolveStringValue(strVal)
        }
      }
      super.doProcessProperties(beanFactoryToProcess, wrappedResolver)
    }
  }
}
