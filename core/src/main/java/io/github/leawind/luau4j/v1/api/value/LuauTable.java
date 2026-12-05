package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A table as data: an immutable copy of a table's contents.
 *
 * <p>A table is a reference value in Luau, and this type is the convenient representation of what a
 * plain table holds, not the table itself. Two crossings of the same table give two equal copies,
 * and a change the script makes afterwards does not reach a copy the host already holds. Use {@link
 * LuauTableRef} when the host has to keep the table itself: identity, mutation, self-reference and
 * cycles only exist for references.
 *
 * <p>Keys are the keys a table may hold: numbers (finite, and never NaN), strings, booleans,
 * vectors and references. A string key is bytes, so {@link LuauByteString} is a key as well. Nil is
 * not a key and neither is a table that is only a copy, so a mixed, sparse or non-consecutive table
 * is represented exactly as it is. A table with consecutive integer keys is {@linkplain
 * #sequence(List) one shape among others}, not a separate type.
 *
 * <p>An entry holds either a {@link LuauValue} or a {@link HostFunction}: a host function is
 * callable from the script, and a table entry cannot be nil, since a table stores a key only while
 * it has a value. A function the script owns arrives as a {@link LuauFunction} handle.
 *
 * <p>The table may carry one metatable, which gives its instance methods and operators. The
 * metatable is a host table itself and carries no metatable of its own; one metatable may be shared
 * by any number of tables. A metatable field is a normal field, so {@code __metatable} hides the
 * metatable from the script exactly as it does for any other table.
 *
 * <p>A host table reaches the script under the metatable the host gave it. The VM runs {@code
 * __index} when a missing field is read and {@code __newindex} when a missing field is assigned; a
 * method call {@code obj:name()} is an {@code __index} lookup of {@code name}, which is why a
 * metatable answers method calls with {@code __index}. {@code __namecall} is dispatched for
 * userdata and for values with a type metatable, never for a table. {@code __mode} takes effect for
 * the tables a script creates, so a host table stays strong. A read of a host field never runs a
 * metamethod.
 *
 * <p>A host table is a fresh table every time it crosses, so the script's writes to it do not
 * change the host value. It reaches the script read-only unless the {@link
 * io.github.leawind.luau4j.v1.api.runtime.InstanceConfig} asks for mutable host tables. Assigning a
 * field a read-only table holds raises a read-only error, assigning a field it does not hold runs
 * the metatable's {@code __newindex} and the field does not appear either, and a mutable host table
 * accepts the assignment into the copy the VM holds.
 */
public final class LuauTable implements LuauValue {
  private final Map<LuauValue, LuauMember> values;
  private final LuauTable metatable;

  private LuauTable(Map<LuauValue, LuauMember> values, LuauTable metatable) {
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
   * @return a table with no entries and no metatable
   */
  public static LuauTable of() {
    return new LuauTable(Map.of(), null);
  }

  /**
   * Creates a host table holding the given members under string keys.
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
   * Creates a host table holding one member under a string key.
   *
   * @param key1 the key of the member
   * @param value1 the member
   * @return a table with that member and no metatable
   */
  public static LuauTable of(String key1, LuauMember value1) {
    return builder().field(key1, value1).build();
  }

  /**
   * Creates a host table holding two members under string keys.
   *
   * @param key1 the key of the first member
   * @param value1 the first member
   * @param key2 the key of the second member
   * @param value2 the second member
   * @return a table with those members and no metatable
   */
  public static LuauTable of(String key1, LuauMember value1, String key2, LuauMember value2) {
    return builder().field(key1, value1).field(key2, value2).build();
  }

  /**
   * Creates a host table holding three members under string keys.
   *
   * @param key1 the key of the first member
   * @param value1 the first member
   * @param key2 the key of the second member
   * @param value2 the second member
   * @param key3 the key of the third member
   * @param value3 the third member
   * @return a table with those members and no metatable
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
   * Creates a table whose elements sit under the keys 1 to {@code size}.
   *
   * <p>This is the convenient way to write a sequence. A host table and a script table are the same
   * shape, so a sequence the script returns arrives as an ordinary table with those keys.
   *
   * @param elements the elements, in order
   * @return a table with those elements under consecutive integer keys and no metatable
   * @throws NullPointerException if the list or an element is null
   */
  public static LuauTable sequence(List<? extends LuauMember> elements) {
    Objects.requireNonNull(elements, "elements");
    Builder builder = builder();
    int index = 1;
    for (LuauMember element : elements) {
      builder.entry(new LuauNumber(index), element);
      ++index;
    }
    return builder.build();
  }

  /**
   * Returns the entries of this table.
   *
   * @return an immutable map in insertion order, keyed by the Luau key of each entry
   */
  public Map<LuauValue, LuauMember> values() {
    return values;
  }

  /**
   * Returns the member stored under a string key.
   *
   * @param key the Luau string key
   * @return the member, or empty when the table holds none under that key
   * @throws NullPointerException if {@code key} is null
   */
  public Optional<LuauMember> field(String key) {
    return Optional.ofNullable(values.get(new LuauString(key)));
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

  /**
   * Accepts the keys a Luau table may hold.
   *
   * @param key the key
   * @return the key
   * @throws IllegalArgumentException if the value cannot be a table key
   */
  static LuauValue requireKey(LuauValue key) {
    Objects.requireNonNull(key, "table key");
    if (key instanceof LuauString
        || key instanceof LuauByteString
        || key instanceof LuauBoolean
        || key instanceof LuauVector) {
      return key;
    }
    if (key instanceof LuauNumber number) {
      if (!Double.isFinite(number.value())) {
        throw new IllegalArgumentException("A Luau table key must be a finite number");
      }
      return key;
    }
    if (key instanceof LuauHandle) {
      return key;
    }
    throw new IllegalArgumentException(
        "A Luau table key must be a number, a string, a boolean, a vector or a reference, not "
            + key.getClass().getSimpleName());
  }

  /** Collects entries and an optional metatable into one immutable table. */
  public static final class Builder {
    private final Map<LuauValue, LuauMember> values = new LinkedHashMap<>();
    private LuauTable metatable;

    private Builder() {}

    /**
     * Adds a member under a string key.
     *
     * @param key the Luau string key
     * @param value the member
     * @return this builder
     * @throws NullPointerException if an argument is null
     * @throws IllegalArgumentException if the key is not well-formed UTF-16 or the value is neither
     *     a {@link LuauValue} nor a {@link HostFunction}
     */
    public Builder field(String key, LuauMember value) {
      return entry(new LuauString(key), value);
    }

    /**
     * Adds a member under any key a table may hold.
     *
     * @param key the Luau key
     * @param value the member
     * @return this builder
     * @throws NullPointerException if an argument is null
     * @throws IllegalArgumentException if the key cannot be a table key, the value is nil, or the
     *     value is neither a {@link LuauValue} nor a {@link HostFunction}
     */
    public Builder entry(LuauValue key, LuauMember value) {
      LuauValue validatedKey = requireKey(key);
      LuauMember supported = requireSupported(value);
      if (supported instanceof LuauNil) {
        throw new IllegalArgumentException(
            "A Luau table cannot hold nil under a key: assigning nil removes the entry");
      }
      if (values.put(validatedKey, supported) != null) {
        throw new IllegalArgumentException("Duplicate Luau table key: " + validatedKey);
      }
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
     * @return an immutable table holding the collected entries and metatable
     */
    public LuauTable build() {
      return new LuauTable(Collections.unmodifiableMap(new LinkedHashMap<>(values)), metatable);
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
