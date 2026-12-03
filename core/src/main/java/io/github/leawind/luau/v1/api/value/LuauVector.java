package io.github.leawind.luau.v1.api.value;

/**
 * A three-dimensional vector with single-precision components.
 *
 * <p>Luau has a native vector value, so scripts can use {@code +}, {@code -}, {@code *}, {@code /},
 * unary negation and equality on it without a metatable.
 *
 * <p>Every component must be finite. Vectors with a NaN or infinite component cannot be created on
 * the Java side, and one that a script constructs cannot cross the boundary.
 *
 * @param x the x component
 * @param y the y component
 * @param z the z component
 */
public record LuauVector(float x, float y, float z) implements LuauValue {
  /** Rejects non-finite components. */
  public LuauVector {
    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
      throw new IllegalArgumentException("Luau vector components must be finite");
    }
  }
}
