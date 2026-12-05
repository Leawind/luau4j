package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * A coroutine of a paused program.
 *
 * <p>The debugger lists every coroutine the program created, together with the ones the current
 * pause suspended. The position inside the suspended chain is what {@link #pauseIndex()} reports:
 * zero is the coroutine that reached the breakpoint, and each following index is the coroutine that
 * resumed it.
 *
 * <p>The identity {@link #id()} reports is the one the VM callbacks use: {@link
 * io.github.leawind.luau4j.v1.api.runtime.HostCallbacks#userthread(long, long)} and the debugger
 * hooks name threads by it, so an event reported there matches the handle listed for the same
 * coroutine.
 *
 * <p>The status and the frame count are the ones the debugger observed when it built the handle.
 * That makes repeated {@code threads()} calls within one pause cheap, and it means the numbers are
 * a snapshot: {@link io.github.leawind.luau4j.v1.api.ScriptDebugger#stackDepth(DebugThread)} asks
 * the VM again and can report a different count for the same coroutine.
 *
 * <p>A coroutine handle addresses the paused program; using one after the invocation continued
 * fails.
 */
public final class DebugThread implements DebugValue {
  private final long id;
  private final Status status;
  private final int pauseIndex;
  private final int stackDepth;

  /**
   * Creates a coroutine handle.
   *
   * <p>The debugger produces the handles it hands out; a handle built by other code is not part of
   * the current pause and every read through it fails.
   *
   * @param id the identity of the coroutine, the same one the VM callbacks report
   * @param status the status the coroutine had when it was observed
   * @param pauseIndex the position in the suspended chain, or {@code -1} when the coroutine is not
   *     part of the current pause
   * @param stackDepth the number of call frames the coroutine held when it was observed
   * @throws NullPointerException if {@code status} is null
   */
  public DebugThread(long id, Status status, int pauseIndex, int stackDepth) {
    this.id = id;
    this.status = Objects.requireNonNull(status, "status");
    this.pauseIndex = pauseIndex;
    this.stackDepth = stackDepth;
  }

  /**
   * Returns the identity of the coroutine.
   *
   * <p>It stays valid for the lifetime of the coroutine, and the VM callbacks name threads by the
   * same value.
   *
   * @return the coroutine identity
   */
  public long id() {
    return id;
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
   * <p>The value is a snapshot taken when the pause was observed, and {@link
   * io.github.leawind.luau4j.v1.api.ScriptDebugger#stackDepth(DebugThread)} reports the live depth.
   *
   * @return the frame count
   */
  public int stackDepth() {
    return stackDepth;
  }

  @Override
  public String toString() {
    return "DebugThread[id="
        + id
        + ", status="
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
    BREAK;

    /**
     * Maps one upstream {@code lua_Status} value.
     *
     * @param status the value of the {@code lua_Status} the VM reported
     * @return the matching status
     * @throws LinkageError if the value is not a {@code lua_Status} this API knows
     */
    public static Status valueOf(int status) {
      return switch (status) {
        case 0 -> OK;
        case 1 -> YIELD;
        case 2 -> RUNTIME_ERROR;
        case 3 -> SYNTAX_ERROR;
        case 4 -> MEMORY_ERROR;
        case 5 -> ERROR_HANDLER;
        case 6 -> BREAK;
        default -> throw new LinkageError("Unknown native coroutine status: " + status);
      };
    }
  }
}
