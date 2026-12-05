package io.github.leawind.luau4j.v1.api.value;

/**
 * A Luau string whose bytes are text.
 *
 * <p>A Luau string is a byte string, so the host represents one whose bytes are valid UTF-8 as this
 * type and every other string as {@link LuauByteString}. The text has to be well-formed UTF-16 so
 * that it can be encoded as UTF-8 without loss; a null value or text containing an unpaired
 * surrogate is rejected.
 *
 * @param value the string contents, in well-formed UTF-16
 */
public record LuauString(String value) implements LuauValue {
  /** Rejects a null value and text that is not well-formed UTF-16. */
  public LuauString {
    value = LuauUtf8.requireWellFormed(value, "value");
  }
}
