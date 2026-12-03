package io.github.leawind.luau.v1.api.runtime;

import java.time.Duration;
import java.util.Objects;

/**
 * Resource usage observed during one Luau invocation.
 *
 * <p>Metrics describe a single invocation: a pause reports the usage up to the pause, and the
 * result of resuming reports the whole invocation. Combine the metrics of several invocations with
 * {@link #plus}.
 *
 * <p>Runtime, interrupt checks, host calls and host output are quantities and add up. The memory
 * fields are levels rather than quantities: {@code currentMemoryBytes} is the level the invocation
 * settled at and {@code peakMemoryBytes} the highest level it observed. Values below are rejected
 * when negative, and the peak may not be below the current memory.
 *
 * @param runtime the accumulated wall-clock runtime
 * @param interruptChecks the number of Luau interrupt checks
 * @param currentMemoryBytes the VM memory in use when the invocation settled
 * @param peakMemoryBytes the highest VM memory usage observed, never below {@code
 *     currentMemoryBytes}
 * @param hostCalls the number of host calls
 * @param hostOutputBytes the number of bytes host functions emitted
 */
public record ExecutionMetrics(
    Duration runtime,
    long interruptChecks,
    long currentMemoryBytes,
    long peakMemoryBytes,
    long hostCalls,
    long hostOutputBytes) {
  /** Rejects negative values and a peak below the current memory. */
  public ExecutionMetrics {
    Objects.requireNonNull(runtime, "runtime");
    if (runtime.isNegative()
        || interruptChecks < 0
        || currentMemoryBytes < 0
        || peakMemoryBytes < currentMemoryBytes
        || hostCalls < 0
        || hostOutputBytes < 0) {
      throw new IllegalArgumentException("Execution metrics must be non-negative and consistent");
    }
  }

  /**
   * Returns the combined usage of this invocation and another one.
   *
   * <p>Runtime, interrupt checks, host calls and host output are added, saturating at {@link
   * Long#MAX_VALUE}. Memory is a level rather than an amount: the current level is taken from
   * {@code other}, which is expected to be the later usage, and the peak is the higher of the two.
   *
   * @param other the usage to combine with this one
   * @return the combined usage
   * @throws NullPointerException if {@code other} is null
   */
  public ExecutionMetrics plus(ExecutionMetrics other) {
    Objects.requireNonNull(other, "other");
    return new ExecutionMetrics(
        runtime.plus(other.runtime),
        saturatedAdd(interruptChecks, other.interruptChecks),
        other.currentMemoryBytes,
        Math.max(peakMemoryBytes, other.peakMemoryBytes),
        saturatedAdd(hostCalls, other.hostCalls),
        saturatedAdd(hostOutputBytes, other.hostOutputBytes));
  }

  private static long saturatedAdd(long left, long right) {
    long sum = left + right;
    return sum < 0 ? Long.MAX_VALUE : sum;
  }
}
