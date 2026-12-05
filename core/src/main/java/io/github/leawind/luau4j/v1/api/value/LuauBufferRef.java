package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.ScriptInstance;
import java.util.Objects;

/**
 * A handle to a Luau buffer: the buffer itself, not a copy of its bytes.
 *
 * <p>A buffer is a reference value upstream, so this handle names the buffer the VM holds. It is
 * the form to use when identity matters: two handles to the same buffer name the same bytes, and a
 * write through a handle is what the script reads next.
 *
 * <p>{@link LuauBuffer} stays the data form: a snapshot of the bytes, rebuilt on every crossing,
 * which the script receives as a fresh buffer it may change without the host seeing it. A handle is
 * how a host observes a buffer the script owns, and how it changes the bytes in place.
 *
 * <p>A handle keeps the buffer reachable until it is closed or its instance is reset or closed. A
 * handle can be used from outside an invocation while the instance is idle, and from inside a host
 * call of its own instance.
 */
public final class LuauBufferRef implements LuauHandle {
  private final HandleState state;

  LuauBufferRef(HandleRegistry registry, long referenceId) {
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
   * Copies the buffer's bytes out.
   *
   * <p>This is the upstream {@code lua_tobuffer}: the buffer's size and a copy of the bytes it
   * holds at this moment.
   *
   * @return a copy of the buffer's bytes
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   */
  public byte[] bytes() {
    return state.instance().bufferBytes(this);
  }

  /**
   * Returns the buffer's size in bytes.
   *
   * @return the size the VM reports
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   */
  public int length() {
    return bytes().length;
  }

  /**
   * Writes bytes into the buffer in place.
   *
   * <p>The bytes replace the buffer's contents from {@code offset} onward; the buffer keeps its
   * size, so a write that would pass its end fails instead of growing it, exactly like writing
   * through the pointer {@code lua_tobuffer} returns.
   *
   * @param offset the zero-based byte offset to write at
   * @param source the bytes to write
   * @throws IllegalArgumentException if the write would pass the end of the buffer
   * @throws IllegalStateException if this handle is not valid, or the instance is not idle and the
   *     call is not inside a host call
   * @throws NullPointerException if {@code source} is null
   */
  public void write(int offset, byte[] source) {
    Objects.requireNonNull(source, "source");
    state.instance().bufferWrite(this, offset, source);
  }

  long referenceSlot() {
    return state.referenceId();
  }

  @Override
  public String toString() {
    return "LuauBufferRef[valid=" + isValid() + "]";
  }
}
