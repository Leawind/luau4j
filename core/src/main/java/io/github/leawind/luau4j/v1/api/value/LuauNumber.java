package io.github.leawind.luau4j.v1.api.value;

/**
 * A Luau number.
 *
 * <p>Luau has one numeric type, so every number is a double.
 *
 * <p>Equality is Java value equality, which is the equality of a record with a floating-point
 * component: {@code -0.0} differs from {@code 0.0} and NaN equals itself. Luau's {@code ==} is the
 * opposite for both, so a host that needs the script's answer compares the doubles itself.
 *
 * @param value the numeric value
 */
public record LuauNumber(double value) implements LuauValue {}
