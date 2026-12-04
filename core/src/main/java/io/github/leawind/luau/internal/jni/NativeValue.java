package io.github.leawind.luau.internal.jni;

import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.value.LuauTable;

public record NativeValue(
    int kind,
    boolean booleanValue,
    double numberValue,
    float x,
    float y,
    float z,
    long reference,
    byte[] bytes,
    NativeValue[] elements,
    byte[][] keysUtf8,
    LuauTable metatable,
    HostFunction function) {
  public NativeValue {
    bytes = bytes == null ? null : bytes.clone();
    elements = elements == null ? null : elements.clone();
    keysUtf8 = deepClone(keysUtf8);
    if (metatable != null && kind != NativeValueCodec.TABLE_KIND) {
      throw new IllegalArgumentException("Only tables carry a metatable");
    }
    if (function != null && kind != NativeValueCodec.FUNCTION_KIND) {
      throw new IllegalArgumentException("Only host function references carry a function");
    }
    if (reference < 0) {
      throw new IllegalArgumentException("A native reference slot must not be negative");
    }
  }

  /**
   * The constructor the native decoder calls: a value decoded from the script carries its reference
   * slot, but never a metatable or a host function.
   */
  public NativeValue(
      int kind,
      boolean booleanValue,
      double numberValue,
      float x,
      float y,
      float z,
      long reference,
      byte[] bytes,
      NativeValue[] elements,
      byte[][] keysUtf8) {
    this(
        kind, booleanValue, numberValue, x, y, z, reference, bytes, elements, keysUtf8, null, null);
  }

  /** A data value with no reference slot. */
  public NativeValue(
      int kind,
      boolean booleanValue,
      double numberValue,
      float x,
      float y,
      float z,
      byte[] bytes,
      NativeValue[] elements,
      byte[][] keysUtf8) {
    this(kind, booleanValue, numberValue, x, y, z, 0, bytes, elements, keysUtf8, null, null);
  }

  /** A data value with no reference slot that carries a metatable or a host function. */
  public NativeValue(
      int kind,
      boolean booleanValue,
      double numberValue,
      float x,
      float y,
      float z,
      byte[] bytes,
      NativeValue[] elements,
      byte[][] keysUtf8,
      LuauTable metatable,
      HostFunction function) {
    this(
        kind,
        booleanValue,
        numberValue,
        x,
        y,
        z,
        0,
        bytes,
        elements,
        keysUtf8,
        metatable,
        function);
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
  public byte[][] keysUtf8() {
    return deepClone(keysUtf8);
  }

  private static byte[][] deepClone(byte[][] values) {
    if (values == null) {
      return null;
    }
    byte[][] copy = values.clone();
    for (int index = 0; index < copy.length; ++index) {
      copy[index] = copy[index] == null ? null : copy[index].clone();
    }
    return copy;
  }
}
