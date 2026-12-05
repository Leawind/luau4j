package io.github.leawind.luau4j.internal.jni;

public record NativeCompilationDiagnostic(
    int stage,
    int severity,
    byte[] codeUtf8,
    byte[] moduleNameUtf8,
    byte[] messageUtf8,
    int startLine,
    int startColumn,
    int endLine,
    int endColumn) {
  public NativeCompilationDiagnostic {
    codeUtf8 = codeUtf8 == null ? null : codeUtf8.clone();
    moduleNameUtf8 = moduleNameUtf8.clone();
    messageUtf8 = messageUtf8.clone();
  }

  /** The upstream identifier of the diagnostic, or null when its stage has none. */
  @Override
  public byte[] codeUtf8() {
    return codeUtf8 == null ? null : codeUtf8.clone();
  }

  @Override
  public byte[] moduleNameUtf8() {
    return moduleNameUtf8.clone();
  }

  @Override
  public byte[] messageUtf8() {
    return messageUtf8.clone();
  }
}
