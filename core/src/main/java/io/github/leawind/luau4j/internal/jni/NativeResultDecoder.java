package io.github.leawind.luau4j.internal.jni;

import io.github.leawind.luau4j.v1.api.compile.CompilationDiagnostic;
import io.github.leawind.luau4j.v1.api.compile.SourceRange;
import io.github.leawind.luau4j.v1.api.debug.FunctionCoverage;
import io.github.leawind.luau4j.v1.api.debug.PauseInfo;
import io.github.leawind.luau4j.v1.api.debug.SourceLocation;
import io.github.leawind.luau4j.v1.api.debug.StackFrame;
import io.github.leawind.luau4j.v1.api.runtime.ErrorValue;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionMetrics;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.HandleRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

public final class NativeResultDecoder {
  private NativeResultDecoder() {}

  /**
   * Decodes a result that carries no handle, which a one-shot execution that closed its VM
   * produces.
   *
   * @param result the native result
   * @return the decoded result
   */
  public static ExecutionResult decodeExecutionResult(NativeExecutionResult result) {
    return decodeExecutionResult(result, null);
  }

  /**
   * Decodes a result.
   *
   * @param result the native result
   * @param handles the reference registry of the VM that produced it, or null when that VM is gone
   * @return the decoded result
   */
  public static ExecutionResult decodeExecutionResult(
      NativeExecutionResult result, HandleRegistry handles) {
    ExecutionMetrics metrics =
        new ExecutionMetrics(
            Duration.ofNanos(result.elapsedNanos()),
            result.interruptChecks(),
            result.currentMemoryBytes(),
            result.peakMemoryBytes(),
            result.hostCalls(),
            result.hostOutputBytes());
    String message =
        result.messageUtf8() == null
            ? ""
            : new String(result.messageUtf8(), StandardCharsets.UTF_8);
    Optional<ErrorValue> errorValue = decodeErrorValue(result.errorValue(), handles);
    return switch (result.status()) {
      case 0 ->
          new ExecutionResult.Completed(
              NativeValueCodec.fromNativeValues(result.values(), handles), metrics);
      case 1 -> new ExecutionResult.RuntimeFailed(message, errorValue, metrics);
      case 2 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.RUNTIME, message, errorValue, metrics);
      case 3 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.INTERRUPT_CHECKS, message, errorValue, metrics);
      case 4 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.MEMORY, message, errorValue, metrics);
      case 5 -> new ExecutionResult.RuntimeFailed(message, errorValue, metrics);
      case 6 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.VALUE_CODEC, message, errorValue, metrics);
      case 7 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.HOST_CALLS, message, errorValue, metrics);
      case 8 ->
          new ExecutionResult.LimitExceeded(
              ExecutionResult.LimitExceeded.Kind.HOST_OUTPUT, message, errorValue, metrics);
      case 9 -> new ExecutionResult.Paused(decodePauseInfo(result.pauseInfo()), metrics);
      case 10 -> new ExecutionResult.Terminated(message, metrics);
      case 11 ->
          new ExecutionResult.Yielded(
              NativeValueCodec.fromNativeValues(result.values(), handles), metrics);
      default -> throw new LinkageError("Unknown native execution status: " + result.status());
    };
  }

  /**
   * Decodes the error value of a callback, which carries no VM.
   *
   * <p>A callback reports a snapshot rather than a value the host may keep, so a reference value
   * arrives as its Luau type name and the decode needs no reference registry.
   *
   * @param nativeError the encoded error value, or null when the failure carried none
   * @return the error value, or empty when there is none
   */
  public static Optional<ErrorValue> decodeErrorValue(NativeErrorValue nativeError) {
    return decodeErrorValue(nativeError, null);
  }

  public static Optional<ErrorValue> decodeErrorValue(
      NativeErrorValue nativeError, HandleRegistry handles) {
    if (nativeError == null) {
      return Optional.empty();
    }
    NativeValue value = nativeError.value();
    if (value != null) {
      return Optional.of(new ErrorValue.Data(NativeValueCodec.fromNativeValue(value, handles)));
    }
    byte[] typeUtf8 = nativeError.luauTypeUtf8();
    if (typeUtf8 == null) {
      throw new LinkageError("Native error value carried neither a value nor a type name");
    }
    return Optional.of(new ErrorValue.Opaque(new String(typeUtf8, StandardCharsets.UTF_8)));
  }

  public static PauseInfo decodePauseInfo(NativePauseInfo nativePause) {
    if (nativePause == null) {
      throw new LinkageError("Native paused execution did not include pause information");
    }
    PauseInfo.Reason reason =
        switch (nativePause.reason()) {
          case 0 -> PauseInfo.Reason.BREAKPOINT;
          case 1 -> PauseInfo.Reason.REQUESTED;
          case 2 -> PauseInfo.Reason.STEP;
          case 3 -> PauseInfo.Reason.HOST_INTERRUPT;
          default -> throw new LinkageError("Unknown native pause reason: " + nativePause.reason());
        };
    SourceLocation location =
        new SourceLocation(
            new String(nativePause.moduleNameUtf8(), StandardCharsets.UTF_8), nativePause.line());
    List<StackFrame> frames =
        Arrays.stream(nativePause.stackFrames())
            .map(NativeResultDecoder::decodeStackFrame)
            .toList();
    return new PauseInfo(reason, location, nativePause.stackDepth(), frames);
  }

  public static StackFrame decodeStackFrame(NativeStackFrame frame) {
    return new StackFrame(
        new SourceLocation(
            new String(frame.moduleNameUtf8(), StandardCharsets.UTF_8), frame.line()),
        new String(frame.functionNameUtf8(), StandardCharsets.UTF_8));
  }

  public static List<CompilationDiagnostic> decodeDiagnostics(
      NativeCompilationDiagnostic[] diagnostics) {
    return Arrays.stream(diagnostics).map(NativeResultDecoder::decodeDiagnostic).toList();
  }

  /**
   * Decodes the functions a native coverage walk reported.
   *
   * @param coverage the functions, in the order the VM walked them
   * @return the decoded functions
   */
  public static List<FunctionCoverage> decodeCoverage(NativeFunctionCoverage[] coverage) {
    List<FunctionCoverage> functions = new ArrayList<>(coverage.length);
    for (NativeFunctionCoverage function : coverage) {
      functions.add(
          new FunctionCoverage(
              new String(function.nameUtf8(), StandardCharsets.UTF_8),
              function.lineDefined(),
              function.depth(),
              function.lineHits()));
    }
    return List.copyOf(functions);
  }

  public static CompilationDiagnostic decodeDiagnostic(NativeCompilationDiagnostic diagnostic) {
    String moduleName = new String(diagnostic.moduleNameUtf8(), StandardCharsets.UTF_8);
    String message = new String(diagnostic.messageUtf8(), StandardCharsets.UTF_8);
    byte[] codeUtf8 = diagnostic.codeUtf8();
    Optional<String> code =
        codeUtf8 == null
            ? Optional.empty()
            : Optional.of(new String(codeUtf8, StandardCharsets.UTF_8));
    SourceRange sourceRange =
        new SourceRange(
            diagnostic.startLine(),
            diagnostic.startColumn(),
            diagnostic.endLine(),
            diagnostic.endColumn());
    return new CompilationDiagnostic(
        decodeStage(diagnostic.stage()),
        decodeSeverity(diagnostic.severity()),
        code,
        moduleName,
        message,
        sourceRange);
  }

  private static CompilationDiagnostic.Stage decodeStage(int stage) {
    return switch (stage) {
      case 0 -> CompilationDiagnostic.Stage.PARSE;
      case 1 -> CompilationDiagnostic.Stage.TYPE;
      case 2 -> CompilationDiagnostic.Stage.LINT;
      case 3 -> CompilationDiagnostic.Stage.COMPILE;
      case 4 -> CompilationDiagnostic.Stage.TIMEOUT;
      default -> throw new LinkageError("Unknown native compilation diagnostic stage: " + stage);
    };
  }

  private static CompilationDiagnostic.Severity decodeSeverity(int severity) {
    return switch (severity) {
      case 0 -> CompilationDiagnostic.Severity.ERROR;
      case 1 -> CompilationDiagnostic.Severity.WARNING;
      default ->
          throw new LinkageError("Unknown native compilation diagnostic severity: " + severity);
    };
  }
}
