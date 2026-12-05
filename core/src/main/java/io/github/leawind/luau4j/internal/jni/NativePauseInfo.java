package io.github.leawind.luau4j.internal.jni;

/**
 * The debugger state a native pause reported.
 *
 * @param reason which event stopped execution
 * @param moduleNameUtf8 the module the pause stopped in, UTF-8
 * @param line the line the pause stopped at
 * @param stackDepth the number of call frames the paused program holds
 * @param stackFrames the innermost frames, capped by the native side
 */
public record NativePauseInfo(
    int reason, byte[] moduleNameUtf8, int line, int stackDepth, NativeStackFrame[] stackFrames) {
  public NativePauseInfo {
    moduleNameUtf8 = moduleNameUtf8.clone();
    stackFrames = stackFrames.clone();
  }

  @Override
  public byte[] moduleNameUtf8() {
    return moduleNameUtf8.clone();
  }

  @Override
  public NativeStackFrame[] stackFrames() {
    return stackFrames.clone();
  }
}
