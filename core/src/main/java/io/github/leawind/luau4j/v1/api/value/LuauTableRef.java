package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.ScriptInstance;
import java.util.Objects;

/**
 * A handle to a Luau table: the table itself, not a copy of it.
 *
 * <p>A table is a reference value upstream, so this handle names the table the VM holds. It is the
 * form to use when identity matters: two handles to the same table name the same value, a write
 * through a handle is what the script sees, and a self-referencing or otherwise cyclic object graph
 * reaches the host this way.
 *
 * <p>{@link LuauTable} stays the convenient representation of a table as data: an immutable copy of
 * a plain table's contents, rebuilt on every crossing. A copy cannot carry a cycle and cannot be
 * written; a handle can do both.
 *
 * <p>Reads and writes are the raw operations of an embedded VM, {@code lua_rawget} and {@code
 * lua_rawset}: they look at the table's own entries and never run a metamethod. A write to a
 * read-only table fails with an {@link IllegalStateException} carrying the error the VM raised.
 *
 * <p>A handle keeps the table reachable until it is closed or its instance is reset or closed. A
 * handle can be used from outside an invocation while the instance is idle, and from inside a host
 * call of its own instance.
 */
public final class LuauTableRef implements LuauHandle {
  private final HandleState state;

  LuauTableRef(HandleRegistry registry, long referenceId) {
    this.state = new HandleState(this, registry, referenceId);
  }

  @Override
  public ScriptInstance instance() {
    return state.instance();
  }

  @Override
  public boolean isValid() {
    return state.isValid();
  }

  @Override
  public void close() {
    state.close();
  }

  /**
   * Reads one entry with the upstream {@code lua_rawget}.
   *
   * @param key the key to read
   * @return the value stored under the key, {@link LuauNil#INSTANCE} when the table holds none
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   * @throws NullPointerException if {@code key} is null
   */
  public LuauValue get(LuauValue key) {
    Objects.requireNonNull(key, "key");
    return state.instance().tableGet(this, key);
  }

  /**
   * Writes one entry with the upstream {@code lua_rawset}.
   *
   * <p>The value crosses the boundary like any other value, so a host function and a handle are
   * accepted as well as data.
   *
   * @param key the key to write
   * @param value the value to store; a host function becomes callable from the script
   * @throws IllegalStateException if this handle is not valid, the table is read-only, or the
   *     instance is not idle and the call is not inside a host call
   * @throws NullPointerException if an argument is null
   */
  public void set(LuauValue key, LuauMember value) {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(value, "value");
    state.instance().tableSet(this, key, value);
  }

  /**
   * Returns the length of the table, which is the upstream {@code lua_objlen}.
   *
   * @return the number of consecutive entries the table reports from key 1
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   */
  public int length() {
    return state.instance().tableLength(this);
  }

  /**
   * Copies the contents of the table as data.
   *
   * <p>This is the same representation a plain script table arrives as, so a host that wants a
   * stable snapshot of a table it holds a handle to can take one. A cycle in the table is broken by
   * a nested handle, exactly as it is when the table crosses as a value.
   *
   * @return an immutable copy of the table's own entries
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   */
  public LuauTable toTable() {
    return state.instance().tableCopy(this);
  }

  long referenceSlot() {
    return state.referenceId();
  }

  @Override
  public String toString() {
    return "LuauTableRef[valid=" + isValid() + "]";
  }
}
