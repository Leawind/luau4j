package io.github.leawind.luau4j.internal.jni;

/**
 * The outcome of one host call, as native code reads it.
 *
 * @param status how the call ended
 * @param values the values a completed call returns
 * @param messageUtf8 the message a failure reports to the script, or null
 * @param outputBytes the host output bytes the call charged
 * @param errorValue the value a declared failure raises in the script instead of the message, or
 *     null when the failure reports only a message
 */
public record NativeHostCallResult(
    int status,
    NativeValue[] values,
    byte[] messageUtf8,
    long outputBytes,
    NativeValue errorValue) {
  public NativeHostCallResult {
    values = values == null ? new NativeValue[0] : values.clone();
    messageUtf8 = messageUtf8 == null ? null : messageUtf8.clone();
    if (outputBytes < 0) {
      throw new IllegalArgumentException("Host output byte count must not be negative");
    }
  }

  /** Creates a result whose failure reports no error value beyond its message. */
  public NativeHostCallResult(
      int status, NativeValue[] values, byte[] messageUtf8, long outputBytes) {
    this(status, values, messageUtf8, outputBytes, null);
  }

  @Override
  public NativeValue[] values() {
    return values.clone();
  }

  @Override
  public byte[] messageUtf8() {
    return messageUtf8 == null ? null : messageUtf8.clone();
  }
}
