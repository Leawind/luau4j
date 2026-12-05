package io.github.leawind.luau4j.v1.api.value;

import java.util.Arrays;
import java.util.Objects;

/**
 * An immutable byte buffer.
 *
 * <p>This is the data form of a buffer: the host supplies it as a value and the script receives a
 * fresh buffer of its own, so a later change to the caller's array never reaches the script. A
 * buffer the script already holds crosses back as a {@link LuauBufferRef}, which names the bytes
 * instead of copying them.
 */
public final class LuauBuffer implements LuauValue {
  private final byte[] value;

  /**
   * Creates a buffer holding a copy of the given bytes.
   *
   * @param value the bytes to copy
   * @throws NullPointerException if {@code value} is null
   */
  public LuauBuffer(byte[] value) {
    this.value = Objects.requireNonNull(value, "value").clone();
  }

  /**
   * Returns a copy of the buffer contents.
   *
   * @return a fresh array holding the contents
   */
  public byte[] value() {
    return value.clone();
  }

  @Override
  public boolean equals(Object object) {
    return object instanceof LuauBuffer other && Arrays.equals(value, other.value);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(value);
  }

  @Override
  public String toString() {
    return "LuauBuffer[length=" + value.length + "]";
  }
}
