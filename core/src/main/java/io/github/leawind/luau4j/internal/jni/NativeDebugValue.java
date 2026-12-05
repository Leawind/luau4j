package io.github.leawind.luau4j.internal.jni;

/**
 * One value read from a paused VM.
 *
 * <p>The kind selects which member carries the payload: {@code 0} a data value, {@code 1} a
 * retained function, {@code 2} a coroutine, {@code 3} a value with no host representation. The type
 * name and description are UTF-8 and describe the value for the opaque kind.
 *
 * @param kind which member carries the payload
 * @param data the data value, or {@code null} for another kind
 * @param function the retained closure, or {@code null} for another kind
 * @param thread the coroutine, or {@code null} for another kind
 * @param typeNameUtf8 the Luau type name of an opaque value, empty otherwise
 * @param descriptionUtf8 why an opaque value has no host representation, empty otherwise
 * @param identity the identity {@code lua_topointer} reports for an opaque value, or 0 when the
 *     value has none
 */
public record NativeDebugValue(
    int kind,
    NativeValue data,
    NativeDebugFunction function,
    NativeDebugThread thread,
    byte[] typeNameUtf8,
    byte[] descriptionUtf8,
    long identity) {
  public NativeDebugValue {
    typeNameUtf8 = typeNameUtf8.clone();
    descriptionUtf8 = descriptionUtf8.clone();
  }

  @Override
  public byte[] typeNameUtf8() {
    return typeNameUtf8.clone();
  }

  @Override
  public byte[] descriptionUtf8() {
    return descriptionUtf8.clone();
  }
}
