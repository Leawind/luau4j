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
 * One call from Java into Luau. The measurements include both halves of the value codec, so the
 * difference between returning a number and returning a table of the same length is what moving
 * values costs; {@code buildOnly} runs the identical loop and keeps the table inside Luau.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Thread)
public class InvocationBenchmark {

  private CompiledChunk chunk;
  private ScriptInstance instance;

  @Setup
  public void setUp() {
    chunk = LuauRuntime.compile("main", Fixtures.SOURCE).chunk().orElseThrow();
    instance = chunk.createInstance();
    instance.initialize();
    instance.bindExports(0);
  }

  @TearDown
  public void tearDown() {
    instance.close();
    chunk.close();
  }

  @Benchmark
  public ExecutionResult add() {
    return instance.invokeExport("add", Fixtures.TWO_ARGUMENTS);
  }

  @Benchmark
  public ExecutionResult eight() {
    return instance.invokeExport("eight", Fixtures.EIGHT_ARGUMENTS);
  }

  @Benchmark
  public ExecutionResult array100() {
    return instance.invokeExport("array", Fixtures.HUNDRED);
  }

  @Benchmark
  public ExecutionResult array1000() {
    return instance.invokeExport("array", Fixtures.THOUSAND);
  }

  @Benchmark
  public ExecutionResult buildOnly1000() {
    return instance.invokeExport("buildOnly", Fixtures.THOUSAND);
  }

  @Benchmark
  public ExecutionResult spin1000() {
    return instance.invokeExport("spin", Fixtures.THOUSAND);
  }
}
