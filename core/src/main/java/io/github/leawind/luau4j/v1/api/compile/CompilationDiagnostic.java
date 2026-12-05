package io.github.leawind.luau4j.v1.api.compile;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One diagnostic the compiler or the type checker reported for a source module.
 *
 * <p>The message is the text upstream produced, unchanged. Source positions are exposed separately
 * through {@link #sourceRange()}, so a host can locate a diagnostic without parsing that text.
 *
 * @param stage the stage that produced the diagnostic
 * @param severity whether the diagnostic fails the stage it came from
 * @param code the upstream identifier of the diagnostic: the error name the analyzer reports
 *     ({@code SyntaxError} or {@code TypeError}) or the name of a lint warning; empty for a stage
 *     that has no such identifier, which is the compile stage
 * @param moduleName the logical module the diagnostic belongs to; for a host global that could not
 *     be declared this is the definition file, named {@code @host-global/<global>}
 * @param message the upstream Luau text
 * @param sourceRange the source span, or {@link SourceRange#UNKNOWN} when the diagnostic has none
 */
public record CompilationDiagnostic(
    Stage stage,
    Severity severity,
    Optional<String> code,
    String moduleName,
    String message,
    SourceRange sourceRange) {
  /** The one-based line a compile error starts on, as {@code luau_compile} writes it. */
  private static final Pattern COMPILE_ERROR_LINE = Pattern.compile("^:(\\d+):");

  /** Rejects null components. */
  public CompilationDiagnostic {
    Objects.requireNonNull(stage, "stage");
    Objects.requireNonNull(severity, "severity");
    code = Objects.requireNonNull(code, "code");
    Objects.requireNonNull(moduleName, "moduleName");
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(sourceRange, "sourceRange");
  }

  /**
   * Creates the diagnostic of a source the compiler refused.
   *
   * <p>{@code luau_compile} reports a failed compilation as a single text, and the text of a parse
   * or compile error starts with the line it happened on in the form {@code ":<line>: "}. That line
   * becomes the start line of the range; the message keeps the text exactly as upstream wrote it,
   * and it carries no chunk name the compiler never saw.
   *
   * @param moduleName the logical module whose compilation failed
   * @param upstreamText the text {@code luau_compile} produced
   * @return a diagnostic with stage {@link Stage#COMPILE}, severity {@link Severity#ERROR} and no
   *     code
   */
  public static CompilationDiagnostic compileFailure(String moduleName, String upstreamText) {
    Objects.requireNonNull(upstreamText, "upstreamText");
    Matcher matcher = COMPILE_ERROR_LINE.matcher(upstreamText);
    SourceRange range = SourceRange.UNKNOWN;
    if (matcher.find()) {
      int line = Integer.parseInt(matcher.group(1));
      range = new SourceRange(line, 0, line, 0);
    }
    return new CompilationDiagnostic(
        Stage.COMPILE, Severity.ERROR, Optional.empty(), moduleName, upstreamText, range);
  }

  /** The stage a diagnostic comes from. */
  public enum Stage {
    /** Parsing the source text. */
    PARSE,
    /** Type checking the source text in the mode it was checked with. */
    TYPE,
    /** Linting the source text. */
    LINT,
    /** Compiling the source to bytecode. */
    COMPILE,
    /**
     * Type checking gave up on a module because it reached the configured time limit.
     *
     * <p>The module has neither passed nor failed the check, so this stage always carries {@link
     * Severity#ERROR}: the result of checking that module is unknown.
     */
    TIMEOUT
  }

  /** How severe a diagnostic is. */
  public enum Severity {
    /** The diagnostic failed the stage it came from. */
    ERROR,
    /** The diagnostic did not stop the stage; lint warnings are the usual source. */
    WARNING
  }
}
