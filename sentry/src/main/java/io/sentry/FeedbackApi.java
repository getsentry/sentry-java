package io.sentry;

import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.protocol.Feedback;
import io.sentry.protocol.SentryId;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

final class FeedbackApi implements IFeedbackApi {

  private final @NotNull IScopes scopes;

  FeedbackApi(final @NotNull IScopes scopes) {
    this.scopes = scopes;
  }

  @Override
  public void show() {
    show(null, null);
  }

  @Override
  public void show(final @Nullable SentryFeedbackOptions.OptionsConfigurator configurator) {
    show(null, configurator);
  }

  @Override
  public void show(
      final @Nullable SentryId associatedEventId,
      final @Nullable SentryFeedbackOptions.OptionsConfigurator configurator) {
    LegacyOptionsBridge.feedbackFormHandlerOf(scopes.getOptions())
        .showForm(associatedEventId, configurator);
  }

  @Override
  public void enableOnShake() {
    scopes.getOptions().getFeedbackOptions().getShakeController().enableOnShake();
  }

  @Override
  public void disableOnShake() {
    scopes.getOptions().getFeedbackOptions().getShakeController().disableOnShake();
  }

  @Override
  public boolean isOnShakeEnabled() {
    return scopes.getOptions().getFeedbackOptions().getShakeController().isOnShakeEnabled();
  }

  @Override
  public @NotNull SentryId capture(final @NotNull Feedback feedback) {
    return scopes.captureFeedback(feedback);
  }

  @Override
  public @NotNull SentryId capture(final @NotNull Feedback feedback, final @Nullable Hint hint) {
    return scopes.captureFeedback(feedback, hint);
  }

  @Override
  public @NotNull SentryId capture(
      final @NotNull Feedback feedback,
      final @Nullable Hint hint,
      final @Nullable ScopeCallback callback) {
    return scopes.captureFeedback(feedback, hint, callback);
  }
}
