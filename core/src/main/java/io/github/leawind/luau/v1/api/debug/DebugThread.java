package io.github.leawind.luau.v1.api.debug;

import java.util.Objects;

/**
 * A coroutine of a paused program.
 *
 * <p>The debugger lists every coroutine the program created, together with the ones the current
 * pause suspended. The position inside the suspended chain is what {@link #pauseIndex()} reports:
 * zero is the coroutine that reached the breakpoint, and each following index is the coroutine that
 * resumed it.
 *
 * <p>A coroutine handle addresses the paused program; using one after the invocation continued
 * fails.
 */
public final class DebugThread implements DebugValue {
  private final Status status;
  private final int pauseIndex;
  private final int stackDepth;

  /**
   * Creates a coroutine handle.
   *
   * <p>The debugger produces the handles it hands out; a handle built by other code is not part of
   * the current pause and every read through it fails.
   *
   * @param status the status the coroutine had when it was observed
   * @param pauseIndex the position in the suspended chain, or {@code -1} when the coroutine is not
   *     part of the current pause
   * @param stackDepth the number of call frames the coroutine holds
   * @throws NullPointerException if {@code status} is null
   */
  public DebugThread(Status status, int pauseIndex, int stackDepth) {
    this.status = Objects.requireNonNull(status, "status");
    this.pauseIndex = pauseIndex;
    this.stackDepth = stackDepth;
  }

  /**
   * Returns the status the coroutine had when the debugger observed it.
   *
   * @return the coroutine status
   */
  public Status status() {
    return status;
  }

  /**
   * Returns the position of this coroutine in the suspended chain.
   *
   * @return the zero-based position, or {@code -1} when the coroutine is not part of the current
   *     pause
   */
  public int pauseIndex() {
    return pauseIndex;
  }

  /**
   * Returns whether the current pause suspended this coroutine.
   *
   * @return {@code true} when {@link #pauseIndex()} is not negative
   */
  public boolean paused() {
    return pauseIndex >= 0;
  }

  /**
   * Returns the number of call frames the coroutine held when it was observed.
   *
   * @return the frame count
   */
  public int stackDepth() {
    return stackDepth;
  }

  @Override
  public String toString() {
    return "DebugThread[status="
        + status
        + ", pauseIndex="
        + pauseIndex
        + ", stackDepth="
        + stackDepth
        + "]";
  }

  /** The status of a coroutine, following the upstream {@code lua_Status} values. */
  public enum Status {
    /** The coroutine is ready to run or has finished. */
    OK,
    /** The coroutine yielded. */
    YIELD,
    /** The coroutine stopped with a runtime error. */
    RUNTIME_ERROR,
    /** The coroutine stopped with a syntax error. */
    SYNTAX_ERROR,
    /** The coroutine stopped because memory ran out. */
    MEMORY_ERROR,
    /** The coroutine stopped while an error handler was running. */
    ERROR_HANDLER,
    /** The coroutine stopped for the debugger. */
    BREAK
  }
}
