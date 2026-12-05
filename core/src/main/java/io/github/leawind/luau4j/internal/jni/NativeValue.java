package io.github.leawind.luau4j.internal.jni;

import io.github.leawind.luau4j.v1.api.host.HostFunction;

/**
 * One value on the wire between Java and native code.
 *
 * @param kind which value this is
 * @param booleanValue the value of a boolean
 * @param numberValue the value of a number
 * @param x the first component of a vector
 * @param y the second component of a vector
 * @param z the third component of a vector
 * @param reference the registry slot of a handle, or 0
 * @param identity the identity of a table within one transfer, or 0, so that the same host table
 *     reaches the VM as the same Luau table
 * @param bytes the payload of a string or a buffer
 * @param elements the nested values of a table or of a list of return values
 * @param keys the keys of a table, parallel to {@code elements}
 * @param metatable the metatable a host table carries, encoded as a value, or null
 * @param function the host function a closure runs, or null
 */
public record NativeValue(
    int kind,
    boolean booleanValue,
    double numberValue,
    float x,
    float y,
    float z,
    long reference,
    int identity,
    byte[] bytes,
    NativeValue[] elements,
    NativeValue[] keys,
    NativeValue metatable,
    HostFunction function) {
  public NativeValue {
    bytes = bytes == null ? null : bytes.clone();
    elements = elements == null ? null : elements.clone();
    keys = keys == null ? null : keys.clone();
    if (metatable != null && kind != NativeValueCodec.TABLE_KIND) {
      throw new IllegalArgumentException("Only tables carry a metatable");
    }
    if (function != null && kind != NativeValueCodec.FUNCTION_KIND) {
      throw new IllegalArgumentException("Only host function references carry a function");
    }
    if (reference < 0) {
      throw new IllegalArgumentException("A native reference slot must not be negative");
    }
    if (identity < 0) {
      throw new IllegalArgumentException("A native value identity must not be negative");
    }
  }

  /** The constructor the native decoder calls. */
  public NativeValue(
      int kind,
      boolean booleanValue,
      double numberValue,
      float x,
      float y,
      float z,
      long reference,
      int identity,
      byte[] bytes,
      NativeValue[] elements,
      NativeValue[] keys) {
    this(
        kind,
        booleanValue,
        numberValue,
        x,
        y,
        z,
        reference,
        identity,
        bytes,
        elements,
        keys,
        null,
        null);
  }

  @Override
  public byte[] bytes() {
    return bytes == null ? null : bytes.clone();
  }

  @Override
  public NativeValue[] elements() {
    return elements == null ? null : elements.clone();
  }

  @Override
  public NativeValue[] keys() {
    return keys == null ? null : keys.clone();
  }
}
