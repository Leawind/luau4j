package io.github.leawind.luau.v1.api.value;

import io.github.leawind.luau.v1.api.host.HostCallException;
import io.github.leawind.luau.v1.api.host.HostFunction;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * An immutable string-keyed table whose members are data or behaviour.
 *
 * <p>An entry holds either a {@link LuauValue} or a {@link HostFunction}: a host function is
 * callable from the script, while the script never hands one back. The table may carry one
 * metatable, which gives its instances methods and operators. The metatable is a host table itself
 * and carries no metatable of its own; one metatable may be shared by any number of tables.
 *
 * <p>A host table reaches the script read-only unless the {@link
 * io.github.leawind.luau.v1.api.runtime.InstanceConfig} asks for mutable host tables. A read-only
 * host table answers a read of a missing key through {@code __index} and raises an error for an
 * assignment to a key it already holds; an assignment to a key it does not hold runs the
 * metatable's {@code __newindex}, which therefore sees host tables like this one as its operand. A
 * mutable host table accepts the assignment into the copy the VM holds, and the Java object behind
 * it never changes.
 *
 * <p>The VM honours the metamethods a metatable defines for reading a missing field ({@code
 * __index}), arithmetic ({@code __add}, {@code __sub}, {@code __mul}, {@code __div}, {@code
 * __idiv}, {@code __mod}, {@code __pow} and {@code __unm}), concatenation ({@code __concat}),
 * length ({@code __len}), comparison ({@code __eq}, {@code __lt} and {@code __le}), conversion to
 * text ({@code __tostring}), iteration ({@code __iter}) and calling the table ({@code __call}). The
 * operands arrive as the arguments of the host function the metamethod names: {@code __add}
 * receives both operands, {@code __unm} and {@code __len} the operand, {@code __index} the table
 * and the key, and {@code __call} the table followed by the call arguments. An operand that is
 * itself a host table arrives as a data table holding its fields. A metamethod returns values like
 * any other host function, and a {@link HostCallException} becomes a Luau error.
 */
public final class LuauTable implements LuauValue {
  private final Map<String, LuauMember> values;
  private final LuauTable metatable;

  private LuauTable(Map<String, LuauMember> values, LuauTable metatable) {
    this.values = values;
    this.metatable = metatable;
  }

  /**
   * Creates a builder for a host table.
   *
   * @return a new builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates an empty host table.
   *
   * @return a table with no members and no metatable
   */
  public static LuauTable of() {
    return new LuauTable(Map.of(), null);
  }

  /**
   * Creates a host table holding the given members.
   *
   * @param values the members, keyed by their Luau string key
   * @return a table with those members and no metatable
   * @throws NullPointerException if the map, a key or a member is null
   * @throws IllegalArgumentException if a key is not well-formed UTF-16 or a member is neither a
   *     {@link LuauValue} nor a {@link HostFunction}
   */
  public static LuauTable of(Map<String, ? extends LuauMember> values) {
    Builder builder = builder();
    Objects.requireNonNull(values, "values").forEach(builder::field);
    return builder.build();
  }

  /**
   * Creates a host table holding one member.
   *
   * @param key1 the key of the member
   * @param value1 the member
   * @return a table with that member and no metatable
   * @throws NullPointerException if an argument is null
   * @throws IllegalArgumentException if the key is not well-formed UTF-16 or the member is neither
   *     a {@link LuauValue} nor a {@link HostFunction}
   */
  public static LuauTable of(String key1, LuauMember value1) {
    return builder().field(key1, value1).build();
  }

  /**
   * Creates a host table holding two members.
   *
   * @param key1 the key of the first member
   * @param value1 the first member
   * @param key2 the key of the second member
   * @param value2 the second member
   * @return a table with those members and no metatable
   * @throws NullPointerException if an argument is null
   * @throws IllegalArgumentException if a key is not well-formed UTF-16 or a member is neither a
   *     {@link LuauValue} nor a {@link HostFunction}
   */
  public static LuauTable of(String key1, LuauMember value1, String key2, LuauMember value2) {
    return builder().field(key1, value1).field(key2, value2).build();
  }

  /**
   * Creates a host table holding three members.
   *
   * @param key1 the key of the first member
   * @param value1 the first member
   * @param key2 the key of the second member
   * @param value2 the second member
   * @param key3 the key of the third member
   * @param value3 the third member
   * @return a table with those members and no metatable
   * @throws NullPointerException if an argument is null
   * @throws IllegalArgumentException if a key is not well-formed UTF-16 or a member is neither a
   *     {@link LuauValue} nor a {@link HostFunction}
   */
  public static LuauTable of(
      String key1,
      LuauMember value1,
      String key2,
      LuauMember value2,
      String key3,
      LuauMember value3) {
    return builder().field(key1, value1).field(key2, value2).field(key3, value3).build();
  }

  /**
   * Returns the members of this table.
   *
   * @return an immutable map, keyed by the Luau string key of each member
   */
  public Map<String, LuauMember> values() {
    return values;
  }

  /**
   * Returns the metatable of this table.
   *
   * @return the metatable, or empty when the table carries none
   */
  public Optional<LuauTable> metatable() {
    return Optional.ofNullable(metatable);
  }

  @Override
  public boolean equals(Object object) {
    return object instanceof LuauTable other
        && values.equals(other.values)
        && Objects.equals(metatable, other.metatable);
  }

  @Override
  public int hashCode() {
    return Objects.hash(values, metatable);
  }

  @Override
  public String toString() {
    return metatable == null
        ? "LuauTable[values=" + values + "]"
        : "LuauTable[values=" + values + ", metatable=" + metatable + "]";
  }

  /** Collects members and an optional metatable into one immutable table. */
  public static final class Builder {
    private final Map<String, LuauMember> values = new LinkedHashMap<>();
    private LuauTable metatable;

    private Builder() {}

    /**
     * Adds a member.
     *
     * @param key the Luau string key
     * @param value the member
     * @return this builder
     * @throws NullPointerException if an argument is null
     * @throws IllegalArgumentException if the key is not well-formed UTF-16 or the value is neither
     *     a {@link LuauValue} nor a {@link HostFunction}
     */
    public Builder field(String key, LuauMember value) {
      String validatedKey = LuauUtf8.requireWellFormed(key, "table key");
      values.put(validatedKey, requireSupported(value));
      return this;
    }

    /**
     * Sets the metatable.
     *
     * @param metatable the metatable, which carries no metatable of its own
     * @return this builder
     * @throws NullPointerException if {@code metatable} is null
     * @throws IllegalArgumentException if the metatable carries a metatable itself
     */
    public Builder metatable(LuauTable metatable) {
      Objects.requireNonNull(metatable, "metatable");
      if (metatable.metatable != null) {
        throw new IllegalArgumentException("A host table metatable must not carry a metatable");
      }
      this.metatable = metatable;
      return this;
    }

    /**
     * Creates the table.
     *
     * @return an immutable table holding the collected members and metatable
     */
    public LuauTable build() {
      return new LuauTable(Map.copyOf(values), metatable);
    }

    private static LuauMember requireSupported(LuauMember member) {
      Objects.requireNonNull(member, "member");
      if (!(member instanceof LuauValue) && !(member instanceof HostFunction)) {
        throw new IllegalArgumentException(
            "A host table member must be a LuauValue or a HostFunction, not "
                + member.getClass().getName());
      }
      return member;
    }
  }
}
