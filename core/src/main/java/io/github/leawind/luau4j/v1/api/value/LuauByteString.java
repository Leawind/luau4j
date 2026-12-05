package io.github.leawind.luau4j.v1.api.value;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * A Luau string whose bytes are not text.
 *
 * <p>A Luau string is a byte string: {@code string.char(0xff)}, {@code string.pack} and a
 * serialized message are all strings, and a table may use one as a key. The host represents a
 * string whose bytes are valid UTF-8 as {@link LuauString} and every other string as this type, so
 * a binary string crosses the boundary instead of failing the call.
 *
 * <p>{@link #bytes()} is the exact content and {@link #text()} is the same content read as UTF-8
 * when that is possible. The two never disagree: a string whose bytes are UTF-8 is a {@link
 * LuauString} and arrives here only when they are not.
 *
 * <p>Equality compares the bytes, and the value is immutable, so it is safe to share between
 * threads.
 *
 * @param bytes the content of the string
 */
public record LuauByteString(byte[] bytes) implements LuauValue {
  /** Rejects a null array by copying the bytes it holds. */
  public LuauByteString {
    bytes = bytes.clone();
  }

  /**
   * Creates a byte string holding the UTF-8 encoding of some text.
   *
   * <p>A string that is already text is a {@link LuauString}; this factory exists for the host that
   * built bytes and knows they happen to be text.
   *
   * @param text the text to encode
   * @return a byte string holding its UTF-8 bytes
   * @throws NullPointerException if {@code text} is null
   */
  public static LuauByteString ofText(String text) {
    return new LuauByteString(text.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Returns the content of the string.
   *
   * @return a copy of the bytes
   */
  @Override
  public byte[] bytes() {
    return bytes.clone();
  }

  /**
   * Returns the content read as UTF-8.
   *
   * @return the text, or empty when the bytes are not valid UTF-8
   */
  public Optional<String> text() {
    try {
      return Optional.of(
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString());
    } catch (CharacterCodingException exception) {
      return Optional.empty();
    }
  }

  /**
   * Returns the number of bytes.
   *
   * @return the length of the content, which is the length Luau reports for the string
   */
  public int length() {
    return bytes.length;
  }

  @Override
  public boolean equals(Object object) {
    return object instanceof LuauByteString other && Arrays.equals(bytes, other.bytes);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(bytes);
  }

  @Override
  public String toString() {
    StringBuilder builder = new StringBuilder("LuauByteString[bytes=").append(bytes.length);
    builder.append(", hex=");
    for (byte value : bytes) {
      builder.append(String.format("%02x", value));
    }
    return builder.append(']').toString();
  }
}
