package io.github.leawind.luau4j.benchmarks;

import io.github.leawind.luau4j.v1.api.LuauRuntime;
import io.github.leawind.luau4j.v1.api.RuntimeInfo;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The one-time cost every process pays before its first script runs: reading the embedded library
 * out of the JAR, verifying it and loading it. A warmup would hide exactly what this measures, so
 * the fork runs the single call cold.
 */
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 0)
@Measurement(iterations = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Benchmark)
public class StartupBenchmark {

  @Benchmark
  public RuntimeInfo load() {
    return LuauRuntime.info();
  }
}
