package io.sentry;

import java.util.List;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Experimental
public final class BaggageHeader {
  public static final @NotNull String BAGGAGE_HEADER = "baggage";

  private final @NotNull String value;

  @Nullable
  public static BaggageHeader fromBaggageAndOutgoingHeader(
      final @NotNull Baggage baggage, final @Nullable List<String> outgoingBaggageHeaders) {
    final @Nullable String thirdPartyHeader;
    if (outgoingBaggageHeaders == null || outgoingBaggageHeaders.isEmpty()) {
      thirdPartyHeader = null;
    } else {
      final Baggage thirdPartyBaggage =
          Baggage.fromHeader(outgoingBaggageHeaders, true, baggage.logger);
      thirdPartyHeader = thirdPartyBaggage.getThirdPartyHeader();
    }
    String headerValue = baggage.toHeaderString(thirdPartyHeader);

    if (headerValue.isEmpty()) {
      return null;
    } else {
      return new BaggageHeader(headerValue);
    }
  }

  public BaggageHeader(final @NotNull String value) {
    this.value = value;
  }

  public @NotNull String getName() {
    return BAGGAGE_HEADER;
  }

  public @NotNull String getValue() {
    return value;
  }
}
