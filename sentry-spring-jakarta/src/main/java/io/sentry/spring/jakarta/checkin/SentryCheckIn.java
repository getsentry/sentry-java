package io.sentry.spring.jakarta.checkin;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;

/** Sends a {@link io.sentry.CheckIn} for the annotated method. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD})
public @interface SentryCheckIn {

  /**
   * Monitor slug. If not set, no check-in will be sent.
   *
   * @return monitor slug
   */
  @AliasFor("value")
  String monitorSlug() default "";

  /**
   * Whether to send only send heartbeat events.
   *
   * <p>A hearbeat check-in means there's no separate IN_PROGRESS check-in at the start of the jobs
   * execution. Only the check-in after finishing the job will be sent.
   *
   * @return true if only heartbeat check-ins should be sent.
   */
  boolean heartbeat() default false;

  /**
   * Whether to send the schedule and zone from the method's {@code @Scheduled} with check-ins, so
   * Sentry creates or updates the monitor.
   *
   * <p>Set to false to not send the schedule as the monitor config. Defaults to true. Heartbeat
   * check-ins never send a monitor config.
   *
   * @return whether to send a monitor config
   */
  boolean upsertMonitorConfig() default true;

  /**
   * Monitor slug. If not set, no check-in will be sent.
   *
   * <p>Placeholders and SpEL expressions in the slug are resolved. If resolving fails, the
   * unresolved slug is used, so check-ins go to a monitor that likely does not exist. The failure
   * is only logged as a warning through {@link io.sentry.SentryOptions#getLogger()}, which by
   * default prints only when debug is enabled.
   *
   * @return monitor slug
   */
  @AliasFor("monitorSlug")
  String value() default "";
}
