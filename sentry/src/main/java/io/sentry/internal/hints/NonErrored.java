package io.sentry.internal.hints;

import org.jetbrains.annotations.ApiStatus;

/**
 * Marker interface for an event that has an exception but is not an error, such as a non-fatal ANR.
 * The event does not mark the session as errored and does not trigger an error replay.
 */
@ApiStatus.Internal
public interface NonErrored {}
