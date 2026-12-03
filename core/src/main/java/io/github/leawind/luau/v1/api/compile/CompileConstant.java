package io.github.leawind.luau.v1.api.compile;

import io.github.leawind.luau.internal.jni.NativeBindings;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The value holder a {@link LibraryMemberConstantCallback} fills in for one library member.
 *
 * <p>An instance is passed to the callback during compilation and is valid only until that call
 * returns. Calling a setter outside the callback fails with {@link IllegalStateException}.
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
   * Sets the member to a string.
   *
   * @param value the value; it may contain NUL and is copied before this method returns
   */
  public void string(String value) {
    Objects.requireNonNull(value, "value");
    NativeBindings.setCompileConstantString(handle, value.getBytes(StandardCharsets.UTF_8));
  }
}
