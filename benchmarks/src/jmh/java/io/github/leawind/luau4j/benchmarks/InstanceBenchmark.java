package io.github.leawind.luau4j.benchmarks;

import io.github.leawind.luau4j.v1.api.CompiledChunk;
import io.github.leawind.luau4j.v1.api.LuauRuntime;
import io.github.leawind.luau4j.v1.api.ScriptInstance;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Setting up a VM and running a compiled chunk. {@code createInitialize} is the whole two-step
 * path, so {@code initialize} alone is that measurement minus {@code createInstance}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Thread)
public class InstanceBenchmark {

  private CompiledChunk chunk;

  @Setup
  public void setUp() {
    chunk = LuauRuntime.compile("main", Fixtures.SOURCE).chunk().orElseThrow();
  }

  @TearDown
  public void tearDown() {
    chunk.close();
  }

  @Benchmark
  public void createInstance() {
    chunk.createInstance().close();
  }

  @Benchmark
  public ExecutionResult createInitialize() {
    try (ScriptInstance instance = chunk.createInstance()) {
      return instance.initialize();
    }
  }

  @Benchmark
  public ExecutionResult execute() {
    return chunk.execute();
  }
}
