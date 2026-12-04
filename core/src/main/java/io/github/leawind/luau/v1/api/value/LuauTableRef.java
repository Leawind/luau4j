package io.github.leawind.luau.v1.api.value;

import io.github.leawind.luau.v1.api.ScriptInstance;

/**
 * A handle to a Luau table.
 *
 * <p>A table is a reference value upstream, so a handle names the table the VM holds. This is the
 * form to use when identity matters: a self-referencing or otherwise cyclic object graph reaches
 * the host through handles like this one, and two handles to the same table name the same value.
 *
 * <p>{@link LuauTable} stays the convenient representation of a table as data: it is an immutable
 * copy of a plain table's contents, rebuilt on every crossing. Reach for a handle when the host has
 * to keep the table itself.
 *
 * <p>A handle keeps the table reachable until it is closed or its instance is reset or closed.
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

  long referenceSlot() {
    return state.referenceId();
  }

  @Override
  public String toString() {
    return "LuauTableRef[valid=" + isValid() + "]";
  }
}
