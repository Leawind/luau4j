package io.github.leawind.luau.v1.api.debug;

import java.util.Objects;

/**
 * One call frame of a paused program.
 *
 * <p>A frame addresses a level inside one coroutine, so it carries both. The level is the one
 * {@link io.github.leawind.luau.v1.api.ScriptDebugger#frameInfo(DebugFrame)} reports, and reading a
 * frame after the paused invocation continued fails.
 */
public final class DebugFrame {
  private final DebugThread thread;
  private final int level;

  /**
   * Creates a frame address.
   *
   * <p>The debugger produces the frames it hands out; an address built by other code is not part of
   * the current pause and every read through it fails.
   *
   * @param thread the coroutine the frame belongs to
   * @param level the call level inside that coroutine, zero being the innermost frame
   * @throws NullPointerException if {@code thread} is null
   * @throws IllegalArgumentException if {@code level} is negative
   */
  public DebugFrame(DebugThread thread, int level) {
    this.thread = Objects.requireNonNull(thread, "thread");
    if (level < 0) {
      throw new IllegalArgumentException("Frame level must not be negative");
    }
    this.level = level;
  }

  /**
   * Returns the coroutine this frame belongs to.
   *
   * @return the coroutine handle
   */
  public DebugThread thread() {
    return thread;
  }

  /**
   * Returns the call level inside the coroutine.
   *
   * @return the zero-based level, zero being the innermost frame
   */
  public int level() {
    return level;
  }

  @Override
  public String toString() {
    return "DebugFrame[thread=" + thread + ", level=" + level + "]";
  }
}
