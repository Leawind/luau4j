package io.github.leawind.luau4j.internal.jni;

import io.github.leawind.luau4j.internal.loader.NativeLibraryLoader;
import io.github.leawind.luau4j.v1.api.compile.LibraryMemberConstantCallback;
import io.github.leawind.luau4j.v1.api.compile.LibraryMemberTypeCallback;
import io.github.leawind.luau4j.v1.api.host.HostCallContext;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.runtime.HostCallbacks;

public final class NativeBindings {
  public static final int EXPECTED_ABI_VERSION = 1;

  static {
    NativeLibraryLoader.load();
    int actualAbiVersion = abiVersion();
    if (actualAbiVersion != EXPECTED_ABI_VERSION) {
      throw new LinkageError(
          "Luau JNI ABI mismatch: expected "
              + EXPECTED_ABI_VERSION
              + ", found "
              + actualAbiVersion);
    }
  }

  private NativeBindings() {}

  public static native int abiVersion();

  public static native String luauVersion();

  public static native String luauCommit();

  public static native NativeCompilationResult compileWithOptions(
      byte[] chunkNameUtf8,
      byte[] sourceUtf8,
      int optimizationLevel,
      int debugLevel,
      int typeInfoLevel,
      int coverageLevel,
      byte[] vectorLibUtf8,
      byte[] vectorCtorUtf8,
      byte[] vectorTypeUtf8,
      int vectorPrecision,
      byte[][] mutableGlobalsUtf8,
      byte[][] userdataTypesUtf8,
      byte[][] librariesWithKnownMembersUtf8,
      LibraryMemberTypeCallback libraryMemberTypeCallback,
      LibraryMemberConstantCallback libraryMemberConstantCallback,
      byte[][] disabledBuiltinsUtf8);

  public static native NativeCompilationDiagnostic[] typecheckModules(
      byte[] rootModuleNameUtf8,
      byte[][] moduleNamesUtf8,
      byte[][] sourcesUtf8,
      byte[][] hostModuleNamesUtf8,
      byte[][] hostModuleDeclarationsUtf8,
      byte[][] globalNamesUtf8,
      byte[][] globalTypeExprsUtf8,
      int mode,
      int solverMode,
      boolean runLintChecks,
      double moduleTimeLimitSeconds,
      boolean applyInternalLimitScaling,
      int libraryMask);

  public static native NativeExecutionResult execute(
      byte[] rootModuleNameUtf8,
      byte[][] moduleNamesUtf8,
      byte[][] bytecodes,
      NativeHostRegistry hostRegistry,
      HostCallContext hostContext,
      long maxRuntimeNanos,
      long maxInterruptChecks,
      long maxHostCalls,
      long maxHostOutputBytes,
      long maxMemoryBytes);

  public static native long createInstance(
      byte[] rootModuleNameUtf8,
      byte[][] moduleNamesUtf8,
      byte[][] bytecodes,
      NativeHostRegistry hostRegistry,
      byte[][] globalNamesUtf8,
      NativeValue[] globalValues,
      long maxMemoryBytes,
      HostCallbacks hostCallbacks,
      int libraryMask,
      boolean sandboxed,
      boolean hostTablesReadonly,
      boolean requireGlobal,
      HostFunction requireLoader,
      byte[][] libraryExtensionNamesUtf8,
      byte[][] libraryExtensionKeysUtf8,
      NativeValue[] libraryExtensionValues);

  public static native NativeExecutionResult executeInstance(
      long handle,
      HostCallContext hostContext,
      long maxRuntimeNanos,
      long maxInterruptChecks,
      long maxHostCalls,
      long maxHostOutputBytes);

  public static native NativeExecutionResult initializeInstance(
      long handle,
      HostCallContext hostContext,
      long maxRuntimeNanos,
      long maxInterruptChecks,
      long maxHostCalls,
      long maxHostOutputBytes);

  public static native NativeExecutionResult call(
      long handle,
      NativeValue callable,
      NativeValue[] arguments,
      HostCallContext hostContext,
      long maxRuntimeNanos,
      long maxInterruptChecks,
      long maxHostCalls,
      long maxHostOutputBytes);

  public static native NativeExecutionResult callExport(
      long handle,
      byte[] exportNameUtf8,
      NativeValue[] arguments,
      HostCallContext hostContext,
      long maxRuntimeNanos,
      long maxInterruptChecks,
      long maxHostCalls,
      long maxHostOutputBytes);

  public static native int bindExports(long handle, int index);

  /**
   * Reports whether an export table was adopted, which only {@link #bindExports} does.
   *
   * @param handle the instance handle
   * @return {@code true} when the instance holds an adopted export table
   */
  public static native boolean hasExports(long handle);

  public static native NativeHostCallResult invokeReference(
      long handle, long referenceId, NativeValue[] arguments);

  public static native void releaseReference(long handle, long referenceId);

  public static native NativeValue referenceGet(long handle, long referenceId, NativeValue key);

  public static native void referenceSet(
      long handle, long referenceId, NativeValue key, NativeValue value);

  public static native int referenceLength(long handle, long referenceId);

  public static native NativeValue referenceEntries(long handle, long referenceId);

  /**
   * Copies the bytes a buffer handle names, the upstream {@code lua_tobuffer}.
   *
   * @param handle the instance handle
   * @param referenceId the reference slot of the buffer
   * @return a copy of the buffer's bytes
   */
  public static native byte[] bufferBytes(long handle, long referenceId);

  /**
   * Writes bytes into a buffer handle in place.
   *
   * @param handle the instance handle
   * @param referenceId the reference slot of the buffer
   * @param offset the byte offset to write at
   * @param source the bytes to write
   */
  public static native void bufferWrite(long handle, long referenceId, int offset, byte[] source);

  /**
   * Reads one global of the instance thread, the upstream {@code lua_getglobal}.
   *
   * @param handle the instance handle
   * @param nameUtf8 the global name
   * @return the value the global holds, {@code nil} when it holds none
   */
  public static native NativeValue getGlobal(long handle, byte[] nameUtf8);

  /**
   * Writes one global of the instance thread, the upstream {@code lua_setglobal}.
   *
   * @param handle the instance handle
   * @param nameUtf8 the global name
   * @param value the value to store
   */
  public static native void setGlobal(long handle, byte[] nameUtf8, NativeValue value);

  public static native int setBreakpoint(
      long handle, byte[] moduleNameUtf8, int line, boolean enabled);

  public static native void requestPauseInstance(long handle);

  public static native void requestTerminateInstance(long handle);

  public static native NativeExecutionResult resumeInstance(
      long handle, HostCallContext hostContext, int stepMode);

  /**
   * Continues a paused invocation by raising an error value in it.
   *
   * <p>This is the upstream {@code lua_resumeerror} on the coroutine the pause suspended.
   *
   * @param handle the instance handle
   * @param hostContext the host capabilities the invocation keeps
   * @param errorValue the value to raise
   * @return the execution result
   */
  public static native NativeExecutionResult resumeInstanceError(
      long handle, HostCallContext hostContext, NativeDebugValue errorValue);

  public static native NativeExecutionResult terminatePausedInstance(long handle);

  public static native void closeInstance(long handle);

  public static native NativeExecutionResult resumeYieldedInstance(
      long handle, NativeValue[] values, HostCallContext hostContext);

  public static native NativeExecutionResult resumeYieldedErrorInstance(
      long handle, NativeValue errorValue, HostCallContext hostContext);

  public static native int gc(long handle, int operation, int data);

  public static native void setCompileConstantNil(long constantHandle);

  public static native void setCompileConstantBoolean(long constantHandle, boolean value);

  public static native void setCompileConstantNumber(long constantHandle, double value);

  public static native void setCompileConstantVector(
      long constantHandle, float x, float y, float z, float w);

  public static native void setCompileConstantVectord(
      long constantHandle, double x, double y, double z, double w);

  public static native void setCompileConstantString(long constantHandle, byte[] valueBytes);

  public static native NativeDebugThread[] debugThreads(long handle);

  public static native int debugStackDepth(long handle, long threadId);

  public static native NativeDebugFrame debugFrameInfo(long handle, long threadId, int level);

  public static native NativeDebugVariable debugLocal(
      long handle, long threadId, int level, int index);

  public static native NativeDebugVariable debugArgument(
      long handle, long threadId, int level, int index);

  public static native byte[] debugSetLocal(
      long handle, long threadId, int level, int index, NativeDebugValue value);

  public static native NativeDebugVariable debugUpvalue(
      long handle, long functionHandle, int index);

  public static native byte[] debugSetUpvalue(
      long handle, long functionHandle, int index, NativeDebugValue value);

  public static native byte[] debugTrace(long handle, long threadId);

  public static native int debugBreakpoint(
      long handle, long functionHandle, int line, boolean enabled);

  public static native int debugAtBreakpoint(long handle, long threadId);

  public static native void debugSingleStep(long handle, long threadId, boolean enabled);

  public static native void debugCallHook(long handle, long threadId, Runnable dispatch);

  /**
   * Walks the coverage of one closure handle.
   *
   * @param handle the instance handle
   * @param referenceId the reference slot of the closure
   * @return the functions the upstream {@code lua_getcoverage} walk reaches
   */
  public static native NativeFunctionCoverage[] coverageReference(long handle, long referenceId);
}
