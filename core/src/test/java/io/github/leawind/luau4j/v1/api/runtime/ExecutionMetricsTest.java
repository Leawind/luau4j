package io.github.leawind.luau4j.v1.api.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ExecutionMetricsTest {
  @Test
  void plusAddsQuantitiesAndTakesMemoryLevels() {
    var first = new ExecutionMetrics(Duration.ofMillis(10), 100, 64, 128, 3, 40);
    var second = new ExecutionMetrics(Duration.ofMillis(20), 200, 32, 96, 5, 60);

    var combined = first.plus(second);

    assertEquals(Duration.ofMillis(30), combined.runtime());
    assertEquals(300, combined.interruptChecks());
    assertEquals(8, combined.hostCalls());
    assertEquals(100, combined.hostOutputBytes());
    assertEquals(32, combined.currentMemoryBytes());
    assertEquals(128, combined.peakMemoryBytes());
  }

  @Test
  void plusSaturatesQuantities() {
    long nearMax = Long.MAX_VALUE - 1;
    var combined =
        new ExecutionMetrics(Duration.ZERO, nearMax, 0, 0, nearMax, nearMax)
            .plus(new ExecutionMetrics(Duration.ZERO, 2, 0, 0, 2, 2));

    assertEquals(Long.MAX_VALUE, combined.interruptChecks());
    assertEquals(Long.MAX_VALUE, combined.hostCalls());
    assertEquals(Long.MAX_VALUE, combined.hostOutputBytes());
  }

  @Test
  void remainingAfterSubtractsUsageAndClampsHostBoundaries() {
    var budget = new ExecutionBudget(Duration.ofSeconds(1), 1_000, 10, 1024);
    var consumed = new ExecutionMetrics(Duration.ofMillis(250), 400, 0, 0, 15, 2048);

    var remaining = budget.remainingAfter(consumed).orElseThrow();

    assertEquals(Duration.ofMillis(750), remaining.maxRuntime());
    assertEquals(600, remaining.maxInterruptChecks());
    assertEquals(0, remaining.maxHostCalls());
    assertEquals(0, remaining.maxHostOutputBytes());
  }

  @Test
  void remainingAfterIsEmptyOnceRuntimeOrInterruptChecksAreUsedUp() {
    var budget = new ExecutionBudget(Duration.ofMillis(50), 1_000);

    assertTrue(
        budget
            .remainingAfter(new ExecutionMetrics(Duration.ofMillis(50), 0, 0, 0, 0, 0))
            .isEmpty());
    assertTrue(
        budget
            .remainingAfter(new ExecutionMetrics(Duration.ofMillis(60), 1_001, 0, 0, 0, 0))
            .isEmpty());
    assertTrue(
        budget.remainingAfter(new ExecutionMetrics(Duration.ZERO, 1_000, 0, 0, 0, 0)).isEmpty());
  }
}
