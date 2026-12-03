package io.github.leawind.luau.v1.api.runtime;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Wall-clock, safepoint, and host-boundary limits for one Luau invocation.
 *
 * <p>The default budget allows 250 milliseconds of runtime, one million interrupt checks, 10,000
 * host calls and 1 MiB of host output. A limit outside its range is rejected with an {@code
 * IllegalArgumentException}.
 *
 * @param maxRuntime the maximum wall-clock runtime, positive and at most one hour
 * @param maxInterruptChecks the maximum number of Luau interrupt checks, positive
 * @param maxHostCalls the maximum number of host calls, non-negative
 * @param maxHostOutputBytes the maximum number of bytes host functions may emit, non-negative
 */
public record ExecutionBudget(
    Duration maxRuntime, long maxInterruptChecks, long maxHostCalls, long maxHostOutputBytes) {
  private static final Duration MAX_RUNTIME = Duration.ofHours(1);

  /**
   * The default budget: 250 milliseconds of runtime, one million interrupt checks, 10,000 host
   * calls and 1 MiB of host output.
   */
  public static final ExecutionBudget DEFAULT =
      new ExecutionBudget(Duration.ofMillis(250), 1_000_000, 10_000, 1024 * 1024);

  /**
   * Creates a budget with the default host-boundary limits.
   *
   * @param maxRuntime the maximum wall-clock runtime, positive and at most one hour
   * @param maxInterruptChecks the maximum number of Luau interrupt checks, positive
   * @throws IllegalArgumentException if a limit is out of range
   * @throws NullPointerException if {@code maxRuntime} is null
   */
  public ExecutionBudget(Duration maxRuntime, long maxInterruptChecks) {
    this(maxRuntime, maxInterruptChecks, DEFAULT.maxHostCalls, DEFAULT.maxHostOutputBytes);
  }

  /** Rejects limits outside their documented ranges. */
  public ExecutionBudget {
    Objects.requireNonNull(maxRuntime, "maxRuntime");
    if (maxRuntime.isZero() || maxRuntime.isNegative()) {
      throw new IllegalArgumentException("Maximum runtime must be positive");
    }
    if (maxRuntime.compareTo(MAX_RUNTIME) > 0) {
      throw new IllegalArgumentException("Maximum runtime must not exceed " + MAX_RUNTIME);
    }
    if (maxInterruptChecks <= 0) {
      throw new IllegalArgumentException("Maximum interrupt checks must be positive");
    }
    if (maxHostCalls < 0) {
      throw new IllegalArgumentException("Maximum host calls must not be negative");
    }
    if (maxHostOutputBytes < 0) {
      throw new IllegalArgumentException("Maximum host output bytes must not be negative");
    }
  }

  /**
   * Returns the runtime limit in nanoseconds.
   *
   * @return the maximum runtime expressed in nanoseconds
   */
  public long maxRuntimeNanos() {
    return maxRuntime.toNanos();
  }

  /**
   * Returns the budget left after the given usage was consumed.
   *
   * <p>Runtime and interrupt checks are hard requirements: a budget cannot express zero of either,
   * so this returns empty once either is used up, and the caller skips the invocation. Host calls
   * and host output may be zero, and are clamped at zero rather than emptying the result.
   *
   * <p>Hosts that share one allowance across several invocations accumulate their {@link
   * ExecutionMetrics} and pass the remainder to the next call.
   *
   * @param consumed the usage to subtract, typically accumulated with {@link ExecutionMetrics#plus}
   * @return the remaining budget, or empty when runtime or interrupt checks are used up
   * @throws NullPointerException if {@code consumed} is null
   */
  public Optional<ExecutionBudget> remainingAfter(ExecutionMetrics consumed) {
    Objects.requireNonNull(consumed, "consumed");
    if (consumed.runtime().compareTo(maxRuntime) >= 0
        || consumed.interruptChecks() >= maxInterruptChecks) {
      return Optional.empty();
    }
    return Optional.of(
        new ExecutionBudget(
            Duration.ofNanos(maxRuntimeNanos() - consumed.runtime().toNanos()),
            maxInterruptChecks - consumed.interruptChecks(),
            Math.max(0, maxHostCalls - consumed.hostCalls()),
            Math.max(0, maxHostOutputBytes - consumed.hostOutputBytes())));
  }
}
