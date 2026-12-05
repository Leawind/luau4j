package io.github.leawind.luau4j.v1.api.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class CompilationDiagnosticTest {
  @Test
  void parsesTheLineOfACompileErrorAndKeepsTheUpstreamText() {
    CompilationDiagnostic diagnostic =
        CompilationDiagnostic.compileFailure("mod", ":12: Unexpected symbol");

    assertEquals(CompilationDiagnostic.Stage.COMPILE, diagnostic.stage());
    assertEquals(CompilationDiagnostic.Severity.ERROR, diagnostic.severity());
    assertEquals(Optional.empty(), diagnostic.code());
    assertEquals("mod", diagnostic.moduleName());
    assertEquals(":12: Unexpected symbol", diagnostic.message());
    assertEquals(new SourceRange(12, 0, 12, 0), diagnostic.sourceRange());
  }

  @Test
  void leavesTheRangeUnknownForTextWithoutALine() {
    CompilationDiagnostic diagnostic =
        CompilationDiagnostic.compileFailure("mod", "mod: bytecode version mismatch");

    assertEquals("mod: bytecode version mismatch", diagnostic.message());
    assertEquals(SourceRange.UNKNOWN, diagnostic.sourceRange());
  }

  @Test
  void theMessageStaysTheUpstreamTextForANonAsciiModule() {
    CompilationDiagnostic diagnostic =
        CompilationDiagnostic.compileFailure("模块😀", ":1: Expected identifier, got '='");

    assertEquals("模块😀", diagnostic.moduleName());
    assertEquals(":1: Expected identifier, got '='", diagnostic.message());
    assertEquals(1, diagnostic.sourceRange().startLine());
    assertFalse(diagnostic.message().contains("模块"), diagnostic::message);
  }
}
