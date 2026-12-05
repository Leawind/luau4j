package io.github.leawind.luau4j.v1.api.compile;

import io.github.leawind.luau4j.internal.jni.NativeBindings;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The value holder a {@link LibraryMemberConstantCallback} fills in for one library member.
 *
 * <p>An instance is passed to the callback during compilation and is valid only while that call
 * runs: upstream owns the storage behind it for the duration of one callback invocation. Using it
 * outside the callback, or in a later callback, fails with {@link IllegalStateException} instead of
 * writing into storage the compiler has already left.
 */
public final class CompileConstant {
  private final long handle;

  CompileConstant(long handle) {
    this.handle = handle;
  }

  /** Sets the member to nil. */
  public void nil() {
    NativeBindings.setCompileConstantNil(handle);
  }

  /**
   * Sets the member to a boolean.
   *
   * @param value the value
   */
  public void booleanValue(boolean value) {
    NativeBindings.setCompileConstantBoolean(handle, value);
  }

  /**
   * Sets the member to a number.
   *
   * @param value the value
   */
  public void number(double value) {
    NativeBindings.setCompileConstantNumber(handle, value);
  }

  /**
   * Sets the member to a vector with 32-bit components.
   *
   * <p>The fourth component is not visible to a VM configured with three-component vectors but can
   * take part in constant folding.
   *
   * @param x the x component
   * @param y the y component
   * @param z the z component
   * @param w the w component
   */
  public void vector(float x, float y, float z, float w) {
    NativeBindings.setCompileConstantVector(handle, x, y, z, w);
  }

  /**
   * Sets the member to a vector with 64-bit components.
   *
   * <p>The fourth component is not visible to a VM configured with three-component vectors but can
   * take part in constant folding.
   *
   * @param x the x component
   * @param y the y component
   * @param z the z component
   * @param w the w component
   */
  public void vectord(double x, double y, double z, double w) {
    NativeBindings.setCompileConstantVectord(handle, x, y, z, w);
  }

  /**
   * Sets the member to the given bytes.
   *
   * <p>The bytes are copied before this method returns. They may hold any value, including NUL and
   * sequences that are not UTF-8, because upstream takes a length next to the pointer.
   *
   * @param value the bytes of the string
   * @throws NullPointerException if {@code value} is null
   */
  public void string(byte[] value) {
    Objects.requireNonNull(value, "value");
    NativeBindings.setCompileConstantString(handle, value);
  }

  /**
   * Sets the member to the UTF-8 encoding of a Java string.
   *
   * <p>This is the shorthand for a string a host writes literally; {@link #string(byte[])} is the
   * entry for bytes that a Java string cannot hold.
   *
   * @param value the value
   * @throws NullPointerException if {@code value} is null
   */
  public void string(String value) {
    Objects.requireNonNull(value, "value");
    string(value.getBytes(StandardCharsets.UTF_8));
  }
}
