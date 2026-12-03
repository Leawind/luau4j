package io.github.leawind.luau.benchmarks;

import io.github.leawind.luau.internal.jni.NativeBindings;
import io.github.leawind.luau.internal.jni.NativeCompilationDiagnostic;
import io.github.leawind.luau.v1.api.LuauRuntime;
import io.github.leawind.luau.v1.api.compile.CompilationResult;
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
 * Compiling one module. The public entry point type checks the sources before compiling them, and
 * the native probes below separate those two halves: {@code typecheck} is the Luau type checker
 * alone and {@code luauCompile} is the bytecode compiler alone.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
@State(Scope.Benchmark)
public class CompilationBenchmark {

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
  public byte[] luauCompile() {
    return NativeBindings.compile(chunkName, source);
  }

  @Benchmark
  public NativeCompilationDiagnostic[] typecheck() {
    return NativeBindings.typecheckModules(
        chunkName,
        new byte[][] {chunkName},
        new byte[][] {source},
        new byte[0][],
        new byte[0][],
        new byte[0][]);
  }
}
