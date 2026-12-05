package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.compile.CompilationDiagnostic;
import io.github.leawind.luau4j.v1.api.compile.SourceRange;
import io.github.leawind.luau4j.v1.api.compile.TypeCheckOptions;
import io.github.leawind.luau4j.v1.api.runtime.StandardLibrary;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TypeCheckTest {
  /** The mode that reports an annotated local receiving the wrong type. */
  private static TypeCheckOptions strict(TypeCheckOptions.Solver solver) {
    return TypeCheckOptions.builder().mode(TypeCheckOptions.Mode.STRICT).solver(solver).build();
  }

  @Test
  void defaultsMatchTheUpstreamAnalyzer() {
    TypeCheckOptions options = TypeCheckOptions.DEFAULT;

    assertEquals(TypeCheckOptions.Mode.NONSTRICT, options.mode());
    assertEquals(TypeCheckOptions.Solver.NEW, options.solver());
    assertTrue(options.lint());
    assertEquals(Optional.empty(), options.moduleTimeLimit());
    assertFalse(options.scaleInternalLimits());
    assertEquals(StandardLibrary.ALL, options.libraries());
    assertEquals(TypeCheckOptions.DEFAULT, TypeCheckOptions.builder().build());
  }

  @Test
  void rejectsANonPositiveModuleTimeLimit() {
    assertThrows(
        IllegalArgumentException.class,
        () -> TypeCheckOptions.builder().moduleTimeLimit(Duration.ZERO).build());
    assertThrows(
        IllegalArgumentException.class,
        () -> TypeCheckOptions.builder().moduleTimeLimit(Duration.ofSeconds(-1)).build());
  }

  @Test
  void theModeDecidesHowMuchTheCheckReports() {
    String source = "local value: number = \"wrong\"\nreturn value";

    // The upstream default mode leaves an annotated local of the wrong type alone.
    assertTrue(LuauRuntime.typecheck("mode-default", source).successful());

    var strictResult =
        LuauRuntime.typecheck(
            "mode-strict",
            source,
            TypeCheckOptions.builder().mode(TypeCheckOptions.Mode.STRICT).build());
    assertFalse(strictResult.successful());
    assertEquals(CompilationDiagnostic.Stage.TYPE, strictResult.diagnostics().get(0).stage());
  }

  @Test
  void bothSolversCanBeSelected() {
    String source = "local value: number = 1\nlocal wrong: number = \"text\"\nreturn wrong";

    var oldSolver =
        LuauRuntime.typecheck("solver-old", source, strict(TypeCheckOptions.Solver.OLD));
    var newSolver =
        LuauRuntime.typecheck("solver-new", source, strict(TypeCheckOptions.Solver.NEW));

    assertFalse(oldSolver.successful(), () -> oldSolver.diagnostics().toString());
    assertFalse(newSolver.successful(), () -> newSolver.diagnostics().toString());
  }

  @Test
  void lintWarningsCarryTheirUpstreamNameAndDoNotFailTheCheck() {
    var result = LuauRuntime.typecheck("lint-on", "local unused = 1\nreturn 2");

    assertTrue(result.successful(), () -> result.diagnostics().toString());
    CompilationDiagnostic warning = result.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.LINT, warning.stage());
    assertEquals(CompilationDiagnostic.Severity.WARNING, warning.severity());
    assertEquals(Optional.of("LocalUnused"), warning.code());
    assertEquals("lint-on", warning.moduleName());
    assertEquals(1, warning.sourceRange().startLine());
    assertTrue(warning.message().contains("unused"), warning::message);
  }

  @Test
  void lintCanBeTurnedOff() {
    var result =
        LuauRuntime.typecheck(
            "lint-off",
            "local unused = 1\nreturn 2",
            TypeCheckOptions.builder().lint(false).build());

    assertTrue(result.successful());
    assertTrue(result.diagnostics().isEmpty(), () -> result.diagnostics().toString());
  }

  @Test
  void theAnalyzedLibrariesAreTheOnesTheVmOpens() {
    String source = "return { probe = function(): any return debug end }";

    assertTrue(LuauRuntime.typecheck("libraries-all", source).successful());

    var baseOnly =
        LuauRuntime.typecheck(
            "libraries-base",
            source,
            TypeCheckOptions.builder().libraries(Set.of(StandardLibrary.BASE)).build());
    assertFalse(baseOnly.successful());
    assertTrue(
        baseOnly.diagnostics().stream()
            .anyMatch(diagnostic -> diagnostic.message().contains("debug")),
        baseOnly::toString);
  }

  @Test
  void aModuleThatRunsOutOfItsTimeLimitGetsItsOwnStage() {
    var result =
        LuauRuntime.typecheck(
            "timeout",
            "local value = 1\nreturn value",
            TypeCheckOptions.builder().moduleTimeLimit(Duration.ofNanos(1)).build());

    assertFalse(result.successful());
    CompilationDiagnostic diagnostic = result.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.TIMEOUT, diagnostic.stage());
    assertEquals(CompilationDiagnostic.Severity.ERROR, diagnostic.severity());
    assertEquals("timeout", diagnostic.moduleName());
    assertTrue(diagnostic.code().isEmpty());
    assertEquals(SourceRange.UNKNOWN, diagnostic.sourceRange());
    assertTrue(diagnostic.message().contains("time limit"), diagnostic::message);
  }
}
