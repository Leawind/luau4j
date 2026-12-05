package io.github.leawind.luau4j.v1.api.compile;

import java.util.List;
import java.util.Objects;

/**
 * Result of type checking a program.
 *
 * <p>Type checking produces diagnostics only: it neither compiles nor runs anything. A result is
 * successful when no diagnostic carries {@link CompilationDiagnostic.Severity#ERROR}, so the lint
 * warnings an enabled linter reports do not make it fail.
 *
 * @param diagnostics the diagnostics, in the order the modules were checked
 */
public record TypeCheckResult(List<CompilationDiagnostic> diagnostics) {
  /** Rejects null arguments and null diagnostics. */
  public TypeCheckResult {
    diagnostics = List.copyOf(Objects.requireNonNull(diagnostics, "diagnostics"));
  }

  /**
   * Returns whether no error was reported.
   *
   * @return {@code true} when no diagnostic has {@link CompilationDiagnostic.Severity#ERROR}
   */
  public boolean successful() {
    return diagnostics.stream()
        .noneMatch(diagnostic -> diagnostic.severity() == CompilationDiagnostic.Severity.ERROR);
  }
}
