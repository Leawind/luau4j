package io.github.leawind.luau4j.v1.api.runtime;

/**
 * The garbage collection operation to perform, one constant per upstream {@code lua_GCOp}.
 *
 * <p>The constants keep the upstream order and meaning, so {@link #STEP}, {@link #SETGOAL}, {@link
 * #SETSTEPMUL} and {@link #SETSTEPSIZE} take their argument from the {@code data} parameter of
 * {@link io.github.leawind.luau4j.v1.api.ScriptInstance#gc} and every other constant ignores it.
 */
public enum GcOperation {
  /** Stops incremental collection. */
  STOP(0),
  /** Resumes incremental collection. */
  RESTART(1),
  /** Runs a full collection cycle; not recommended for latency-sensitive applications. */
  COLLECT(2),
  /** Returns the heap size in kilobytes; the remainder in bytes comes from {@link #COUNTB}. */
  COUNT(3),
  /** Returns the remainder of the heap size in bytes. */
  COUNTB(4),
  /** Returns 1 while collection is running, 0 while it is stopped. */
  ISRUNNING(5),
  /** Performs an explicit collection step of the given number of kilobytes. */
  STEP(6),
  /** Sets the collection goal {@code G} in percent. */
  SETGOAL(7),
  /** Sets the collection step multiplier {@code S} in percent. */
  SETSTEPMUL(8),
  /** Sets the collection step size in kilobytes. */
  SETSTEPSIZE(9),
  /** Returns 1 while collection is paused. */
  ISPAUSED(10);

  private final int code;

  GcOperation(int code) {
    this.code = code;
  }

  /**
   * Returns the upstream operation this constant stands for.
   *
   * @return the {@code lua_GCOp} value
   */
  public int nativeCode() {
    return code;
  }
}
