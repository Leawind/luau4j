package io.github.leawind.luau4j.internal.jni;

public record NativeErrorValue(NativeValue value, byte[] luauTypeUtf8) {
  public NativeErrorValue {
    if ((value == null) == (luauTypeUtf8 == null)) {
      throw new IllegalArgumentException(
          "An error value carries either a decoded value or a Luau type name");
    }
    luauTypeUtf8 = luauTypeUtf8 == null ? null : luauTypeUtf8.clone();
  }

  @Override
  public byte[] luauTypeUtf8() {
    return luauTypeUtf8 == null ? null : luauTypeUtf8.clone();
  }
}
