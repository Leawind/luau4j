package io.github.leawind.luau.v1.api.value;

/**
 * A three-dimensional vector with single-precision components.
 *
 * <p>Luau has a native vector value, so scripts can use {@code +}, {@code -}, {@code *}, {@code /},
 * unary negation and equality on it without a metatable.
 *
 * <p>Components cross the boundary at single precision, unchanged.
 *
 * <p>Equality distinguishes {@code -0.0} from {@code 0.0} and treats NaN as equal to itself, as
 * {@link LuauNumber} does.
 *
 * @param x the x component
 * @param y the y component
 * @param z the z component
 */
public record LuauVector(float x, float y, float z) implements LuauValue {}
