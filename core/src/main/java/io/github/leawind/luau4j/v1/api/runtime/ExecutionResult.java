package io.github.leawind.luau4j.v1.api.runtime;

import io.github.leawind.luau4j.v1.api.debug.PauseInfo;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Result of one sandboxed Luau execution.
 *
 * <p>Execution either completes, yields, pauses in the debugger, fails inside Luau or at the host
 * boundary, stops because a hard limit was reached, or is terminated by the debugger. Every outcome
 * leaves the instance that ran it usable: the globals, the module cache and the bound export table
 * survive a failure, exactly as a Luau state stays usable after a failed call.
 */
public sealed interface ExecutionResult
    permits ExecutionResult.Completed,
        ExecutionResult.Paused,
        ExecutionResult.RuntimeFailed,
        ExecutionResult.LimitExceeded,
        ExecutionResult.Terminated,
        ExecutionResult.Yielded {

  /**
   * Returns the resource usage of the invocation that produced this result.
   *
   * @return the metrics of the invocation
   */
  ExecutionMetrics metrics();

  /**
   * Successful execution and all values returned by the chunk.
   *
   * <p>Every invocation reports everything it returned, whatever operation it was: upstream {@code
   * lua_resume} leaves the values on the stack and no operation consumes one of them.
   *
   * <p>The value list may not contain null.
   *
   * @param values the values the chunk returned, empty when it returned none
   * @param metrics the resource usage of the invocation
   */
  record Completed(List<LuauValue> values, ExecutionMetrics metrics) implements ExecutionResult {
    /** Rejects null arguments and null values. */
    public Completed {
      values = List.copyOf(Objects.requireNonNull(values, "values"));
      Objects.requireNonNull(metrics, "metrics");
    }
  }

  /**
   * A debugger pause that retains a resumable coroutine and its cumulative budget.
   *
   * <p>A paused invocation keeps its instance busy: other invocations are rejected until the
   * debugger resumes, steps or terminates it.
   *
   * @param pauseInfo why and where execution stopped
   * @param metrics the resource usage accumulated up to the pause
   */
  record Paused(PauseInfo pauseInfo, ExecutionMetrics metrics) implements ExecutionResult {
    /** Rejects null arguments. */
    public Paused {
      Objects.requireNonNull(pauseInfo, "pauseInfo");
      Objects.requireNonNull(metrics, "metrics");
    }
  }

  /**
   * A Luau runtime or host boundary error.
   *
   * <p>The message is the Luau error text; for a host function failure it is the message of the
   * {@code HostCallException} that function threw.
   *
   * <p>A script error, a host function failure and a rejected value all arrive as this type: Luau
   * carries an error as one value, so the message is the only distinction, and it holds the script
   * location when Luau reports one.
   *
   * <p>The error value is the value Luau raised. It is empty when the failure was not raised as a
   * value, as when a return value cannot be transferred across the boundary. When the value is a
   * string or a number, the message is its text; otherwise the message names its Luau type, for
   * example {@code "Luau error of type table"}, and the value itself is available through {@link
   * ErrorValue}.
   *
   * @param message the error text, cut at a UTF-8 boundary to at most 64 KiB
   * @param errorValue the error value Luau raised, empty when the failure has none
   * @param metrics the resource usage of the invocation
   */
  record RuntimeFailed(String message, Optional<ErrorValue> errorValue, ExecutionMetrics metrics)
      implements ExecutionResult {
    /** Rejects null arguments. */
    public RuntimeFailed {
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(errorValue, "errorValue");
      Objects.requireNonNull(metrics, "metrics");
    }
  }

  /**
   * Execution stopped because a hard resource limit was reached.
   *
   * <p>When the runtime stopped the resume by raising the limit as a Luau error, the value Luau
   * raised travels here as well: it holds the script location, and the message is its text. A limit
   * the runtime had to stop the resume for reports no value, because Luau raised none.
   *
   * @param kind the limit that stopped execution
   * @param message the error text, empty when there is none
   * @param errorValue the value Luau raised for the limit, empty when it raised none
   * @param metrics the resource usage at the point the limit was hit
   */
  record LimitExceeded(
      Kind kind, String message, Optional<ErrorValue> errorValue, ExecutionMetrics metrics)
      implements ExecutionResult {
    /** Rejects null arguments. */
    public LimitExceeded {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(errorValue, "errorValue");
      Objects.requireNonNull(metrics, "metrics");
    }

    /** The limit that stopped execution. */
    public enum Kind {
      /** The wall-clock runtime limit was reached. */
      RUNTIME,
      /** The interrupt-check budget was used up. */
      INTERRUPT_CHECKS,
      /** The VM heap limit was reached. */
      MEMORY,
      /** The host-call budget was used up. */
      HOST_CALLS,
      /** The host-output budget was used up. */
      HOST_OUTPUT,
      /** A value could not be transferred within the codec limits. */
      VALUE_CODEC
    }
  }

  /**
   * A paused invocation discarded explicitly by its debugger.
   *
   * <p>The VM itself stays usable: the terminated thread is reset, globals and the bound export
   * table survive, and the next invocation starts a fresh coroutine.
   *
   * @param message a human-readable explanation
   * @param metrics the resource usage accumulated before the termination
   */
  record Terminated(String message, ExecutionMetrics metrics) implements ExecutionResult {
    /** Rejects null arguments. */
    public Terminated {
      Objects.requireNonNull(message, "message");
      Objects.requireNonNull(metrics, "metrics");
    }
  }

  /**
   * A script yield that suspends the invocation until its owner resumes it with values.
   *
   * <p>The values are the ones the script passed to {@code coroutine.yield}. The instance stays
   * busy until {@link io.github.leawind.luau4j.v1.api.ScriptInstance#resumeYielded(java.util.List)}
   * supplies the results of the yield expression; a yield does not fault the instance.
   *
   * @param values the values the script yielded, empty when it yielded none
   * @param metrics the resource usage accumulated up to the yield
   */
  record Yielded(List<LuauValue> values, ExecutionMetrics metrics) implements ExecutionResult {
    /** Rejects null arguments and null values. */
    public Yielded {
      values = List.copyOf(Objects.requireNonNull(values, "values"));
      Objects.requireNonNull(metrics, "metrics");
    }
  }
}
