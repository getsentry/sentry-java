package io.sentry.spring7;

import com.jakewharton.nopen.annotation.Open;
import io.sentry.IContinuousProfiler;
import io.sentry.IProfileConverter;
import io.sentry.NoOpContinuousProfiler;
import io.sentry.NoOpProfileConverter;
import io.sentry.Sentry;
import io.sentry.SentryOptions;
import io.sentry.util.InitUtil;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Handles late initialization of the profiler if the application is run with the Opentelemetry
 * Agent in auto-init mode. In that case the agent cannot initialize the profiler yet and falls back
 * to No-Op implementations. This Configuration sets the profiler and converter on the options if
 * that was the case.
 */
@Configuration(proxyBeanMethods = false)
@Open
public class SentryProfilerConfiguration {

  @Bean
  @ConditionalOnMissingBean(name = "sentryOpenTelemetryProfilerConfiguration")
  // Spring creates this bean before Sentry.init, so there are no internal services to take the
  // executor from yet.
  @SuppressWarnings("deprecation")
  public IContinuousProfiler sentryOpenTelemetryProfilerConfiguration() {
    SentryOptions options = Sentry.getGlobalScope().getOptions();
    IContinuousProfiler profiler = NoOpContinuousProfiler.getInstance();

    if (Sentry.isEnabled()) {
      return InitUtil.initializeProfiler(options);
    } else {
      return profiler;
    }
  }

  @Bean
  @ConditionalOnMissingBean(name = "sentryOpenTelemetryProfilerConverterConfiguration")
  public IProfileConverter sentryOpenTelemetryProfilerConverterConfiguration() {
    SentryOptions options = Sentry.getGlobalScope().getOptions();
    IProfileConverter converter = NoOpProfileConverter.getInstance();

    if (Sentry.isEnabled()) {
      return InitUtil.initializeProfileConverter(options);
    } else {
      return converter;
    }
  }
}
