package io.github.leawind.luau4j.v1.api.value;

/**
 * A three-dimensional vector with single-precision components.
 *
 * <p>Luau has a native vector value, so scripts can use {@code +}, {@code -}, {@code *}, {@code /},
 * unary negation and equality on it without a metatable.
 *
 * <p>Components cross the boundary at single precision, unchanged.
 *
 * <p>Equality is Java value equality, which is the equality of a record with floating-point
 * components: {@code -0.0} differs from {@code 0.0} and NaN equals itself. Luau's {@code ==} is the
 * opposite for both, so a host that needs the script's answer compares the components itself.
 * {@link LuauNumber} follows the same Java rule.
 *
 * @param x the x component
 * @param y the y component
 * @param z the z component
 */
public record LuauVector(float x, float y, float z) implements LuauValue {}
