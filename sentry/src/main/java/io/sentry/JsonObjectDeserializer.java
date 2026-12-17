package io.sentry;

import io.sentry.vendor.gson.stream.MalformedJsonException;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class JsonObjectDeserializer {

  private interface NextValue {
    @Nullable
    Object nextValue() throws IOException;
  }

  private interface Token {
    @NotNull
    Object getValue();
  }

  private static final class TokenName implements Token {
    final String value;

    TokenName(@NotNull String value) {
      this.value = value;
    }

    @Override
    public @NotNull Object getValue() {
      return value;
    }
  }

  private static final class TokenPrimitive implements Token {
    final Object value;

    TokenPrimitive(@NotNull Object value) {
      this.value = value;
    }

    @Override
    public @NotNull Object getValue() {
      return value;
    }
  }

  private static final class TokenArray implements Token {
    final ArrayList<Object> value = new ArrayList<>();

    @Override
    public @NotNull Object getValue() {
      return value;
    }
  }

  private static final class TokenMap implements Token {
    final HashMap<String, Object> value = new HashMap<>();

    @Override
    public @NotNull Object getValue() {
      return value;
    }
  }

  private final ArrayList<Token> tokens = new ArrayList<>();

  // Public API

  public @Nullable Object deserialize(@NotNull JsonObjectReader reader) throws IOException {
    parse(reader);
    final Token root = getCurrentToken();
    if (root != null) {
      return root.getValue();
    } else {
      return null;
    }
  }

  // Helper

  private void parse(@NotNull JsonObjectReader reader) throws IOException {
    boolean done = false;
    while (!done) {
      switch (reader.peek()) {
        case BEGIN_ARRAY:
          reader.beginArray();
          pushCurrentToken(new TokenArray());
          break;
        case END_ARRAY:
          reader.endArray();
          done = handleArrayOrMapEnd();
          break;
        case BEGIN_OBJECT:
          reader.beginObject();
          pushCurrentToken(new TokenMap());
          break;
        case END_OBJECT:
          reader.endObject();
          done = handleArrayOrMapEnd();
          break;
        case NAME:
          pushCurrentToken(new TokenName(reader.nextName()));
          break;
        case STRING:
          // avoid method refs on Android due to some issues with older AGP setups
          // noinspection Convert2MethodRef
          done = handlePrimitive(() -> reader.nextString());
          break;
        case NUMBER:
          done = handlePrimitive(() -> nextNumber(reader));
          break;
        case BOOLEAN:
          // avoid method refs on Android due to some issues with older AGP setups
          // noinspection Convert2MethodRef
          done = handlePrimitive(() -> reader.nextBoolean());
          break;
        case NULL:
          reader.nextNull();
          done = handlePrimitive(() -> null);
          break;
        case END_DOCUMENT:
          done = true;
          break;
      }
    }
  }

  private boolean handleArrayOrMapEnd() {
    if (hasOneToken()) {
      return true;
    } else {
      Token arrayOrMapToken = getCurrentToken(); // Array/Map
      popCurrentToken();

      if (getCurrentToken() instanceof TokenName) {
        TokenName tokenName = (TokenName) getCurrentToken();
        popCurrentToken();

        TokenMap tokenMap = (TokenMap) getCurrentToken();
        if (tokenName != null && arrayOrMapToken != null && tokenMap != null) {
          tokenMap.value.put(tokenName.value, arrayOrMapToken.getValue());
        }
      } else if (getCurrentToken() instanceof TokenArray) {
        TokenArray tokenArray = (TokenArray) getCurrentToken();
        if (arrayOrMapToken != null && tokenArray != null) {
          tokenArray.value.add(arrayOrMapToken.getValue());
        }
      }
      return false;
    }
  }

  private boolean handlePrimitive(NextValue callback) throws IOException {
    Object primitive = callback.nextValue();
    if (getCurrentToken() == null && primitive != null) {
      pushCurrentToken(new TokenPrimitive(primitive));
      return true;
    } else if (getCurrentToken() instanceof TokenName) {
      TokenName tokenNameNumber = (TokenName) getCurrentToken();
      popCurrentToken();

      TokenMap tokenMapNumber = (TokenMap) getCurrentToken();
      tokenMapNumber.value.put(tokenNameNumber.value, primitive);

    } else if (getCurrentToken() instanceof TokenArray) {
      TokenArray tokenArrayNumber = (TokenArray) getCurrentToken();
      tokenArrayNumber.value.add(primitive);
    }
    return false;
  }

  /**
   * Returns the next number as an {@link Integer} if it's whole and fits in one. Otherwise, returns
   * a {@link Long} or, if that's too small, a {@link BigInteger} for numbers written as integers
   * (e.g., {@code 9007199254740993}), and a {@link Double} for those written with a fraction or
   * exponent (e.g., {@code 1e10}).
   *
   * <p>Numbers beyond the range of a double, however they're written, are rejected, or read as
   * infinity if the reader is lenient.
   */
  private @NotNull Number nextNumber(@NotNull JsonObjectReader reader) throws IOException {
    // The reader already parsed an integer that fits in a long when it peeked it, so reading it as
    // a long allocates nothing. For other numbers, nextDouble() would round integers beyond 2^53.
    if (reader.isNextLong()) {
      return narrow(reader.nextLong());
    }
    final @NotNull String literal = reader.nextString();
    if (isWrittenAsInteger(literal)) {
      final @NotNull Number integer = parseInteger(literal);
      if (!Double.isInfinite(integer.doubleValue())) {
        return integer;
      }
    }

    final double value = Double.parseDouble(literal);
    if (!reader.isLenient() && Double.isInfinite(value)) {
      throw new MalformedJsonException(
          "Number is too large for a double: " + literal + " at path " + reader.getPreviousPath());
    }
    final int intValue = (int) value;
    if (intValue == value) {
      return intValue;
    }
    return value;
  }

  private static boolean isWrittenAsInteger(final @NotNull String literal) {
    for (int i = 0; i < literal.length(); i++) {
      final char c = literal.charAt(i);
      if (c == '.' || c == 'e' || c == 'E') {
        return false;
      }
    }
    return true;
  }

  /** Only integers beyond the range of a long, and {@code -0}, get here. */
  private static @NotNull Number parseInteger(final @NotNull String literal) {
    final @NotNull BigInteger value = new BigInteger(literal);
    if (value.bitLength() >= Long.SIZE) {
      return value;
    }
    return narrow(value.longValue());
  }

  private static @NotNull Number narrow(final long value) {
    final int intValue = (int) value;
    if (intValue == value) {
      return intValue;
    }
    return value;
  }

  private @Nullable Token getCurrentToken() {
    if (tokens.isEmpty()) {
      return null;
    }
    return tokens.get(tokens.size() - 1);
  }

  private void pushCurrentToken(Token token) {
    tokens.add(token);
  }

  private void popCurrentToken() {
    if (tokens.isEmpty()) {
      return;
    }
    tokens.remove(tokens.size() - 1);
  }

  private boolean hasOneToken() {
    return tokens.size() == 1;
  }
}
