package io.github.leawind.luau4j.benchmarks;

import io.github.leawind.luau4j.internal.jni.NativeBindings;
import io.github.leawind.luau4j.internal.jni.NativeCompilationDiagnostic;
import io.github.leawind.luau4j.v1.api.LuauRuntime;
import io.github.leawind.luau4j.v1.api.compile.CompilationResult;
import java.nio.charset.StandardCharsets;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * Compiling one module, against the analysis alone. The public entry point now compiles only, so
 * {@code compile} is the whole bytecode path; {@code typecheck} is the Luau type checker on its
 * own, which the public API offers as a separate step.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Benchmark)
public class CompilationBenchmark {
  /** The library selection a default VM opens, one bit per {@code StandardLibrary}. */
  private static final int ALL_LIBRARIES = (1 << 11) - 1;

  private byte[] chunkName;
  private byte[] source;

  @Setup
  public void setUp() {
    chunkName = "main".getBytes(StandardCharsets.UTF_8);
    source = Fixtures.SOURCE.getBytes(StandardCharsets.UTF_8);
  }

  @Benchmark
  public CompilationResult compile() {
    return LuauRuntime.compile("main", Fixtures.SOURCE);
  }

  @Benchmark
  public NativeCompilationDiagnostic[] typecheck() {
    return NativeBindings.typecheckModules(
        chunkName,
        new byte[][] {chunkName},
        new byte[][] {source},
        new byte[0][],
        new byte[0][],
        new byte[0][],
        new byte[0][],
        1,
        1,
        true,
        0.0,
        false,
        ALL_LIBRARIES);
  }
}
