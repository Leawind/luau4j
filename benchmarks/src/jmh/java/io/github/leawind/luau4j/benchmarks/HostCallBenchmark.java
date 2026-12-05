package io.github.leawind.luau4j.benchmarks;

import io.github.leawind.luau4j.v1.api.CompiledChunk;
import io.github.leawind.luau4j.v1.api.LuauRuntime;
import io.github.leawind.luau4j.v1.api.ScriptInstance;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The Java boundary: one loop that calls a host function on every iteration and the same loop
 * without a host function. Each operation is a thousand iterations, so the reported time is the
 * cost of one iteration, and the difference between the two is the cost of crossing the boundary.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Thread)
public class HostCallBenchmark {

  private static final int ITERATIONS = 1000;
  private static final ExecutionBudget BUDGET =
      new ExecutionBudget(Duration.ofSeconds(10), 10_000_000, 1_000_000, 1_000_000);
  private static final List<LuauValue> ARGUMENT = Fixtures.THOUSAND;

  private CompiledChunk hostChunk;
  private ScriptInstance hostInstance;
  private CompiledChunk loopChunk;
  private ScriptInstance loopInstance;

  @Setup
  public void setUp() {
    hostChunk =
        LuauRuntime.compile(
                "main", Map.of("main", Fixtures.HOST_SOURCE), List.of(Fixtures.hostModule()))
            .chunk()
            .orElseThrow();
    hostInstance = hostChunk.createInstance();
    hostInstance.initialize(BUDGET);
    hostInstance.bindExports(0);

    loopChunk = LuauRuntime.compile("main", Fixtures.SOURCE).chunk().orElseThrow();
    loopInstance = loopChunk.createInstance();
    loopInstance.initialize(BUDGET);
    loopInstance.bindExports(0);
  }

  @TearDown
  public void tearDown() {
    hostInstance.close();
    loopInstance.close();
    hostChunk.close();
    loopChunk.close();
  }

  @Benchmark
  @OperationsPerInvocation(ITERATIONS)
  public ExecutionResult hostCalls() {
    return hostInstance.invokeExport("loop", ARGUMENT, BUDGET);
  }

  @Benchmark
  @OperationsPerInvocation(ITERATIONS)
  public ExecutionResult loop() {
    return loopInstance.invokeExport("spin", ARGUMENT, BUDGET);
  }
}
