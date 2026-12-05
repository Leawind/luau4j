package io.github.leawind.luau4j.v1.api.compile;

import io.github.leawind.luau4j.v1.api.runtime.StandardLibrary;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The options one type check runs with, mirroring the upstream analysis front end.
 *
 * <p>The defaults are the ones {@code luau-analyze} runs with: mode {@link Mode#NONSTRICT}, solver
 * {@link Solver#NEW}, lint on, and no time limit. Nothing here affects compilation; {@link
 * CompileOptions} holds the separate set of options the compiler reads.
 *
 * @param mode the mode every module is checked in, unless the source itself selects one with a hot
 *     comment such as {@code --!strict}
 * @param solver the type inference solver to run
 * @param lint whether to run the linter and report its warnings
 * @param moduleTimeLimit how long the type checker may spend on one module; empty for no limit,
 *     which is the upstream default
 * @param scaleInternalLimits whether the internal complexity limits are scaled down for a module
 *     that is running out of its {@link #moduleTimeLimit() time limit}; off by default upstream
 * @param libraries the standard libraries the scripts may reach, which the analysis environment
 *     declares and no others; leave this equal to the selection of the {@code InstanceConfig} the
 *     program runs with
 */
public record TypeCheckOptions(
    Mode mode,
    Solver solver,
    boolean lint,
    Optional<Duration> moduleTimeLimit,
    boolean scaleInternalLimits,
    Set<StandardLibrary> libraries) {
  /**
   * The options of the {@code typecheck} overloads that take none: the upstream defaults, with
   * every standard library available.
   */
  public static final TypeCheckOptions DEFAULT = builder().build();

  /** Rejects a non-positive time limit and null components. */
  public TypeCheckOptions {
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(solver, "solver");
    moduleTimeLimit = Objects.requireNonNull(moduleTimeLimit, "moduleTimeLimit");
    moduleTimeLimit.ifPresent(limit -> {
      if (limit.isZero() || limit.isNegative()) {
        throw new IllegalArgumentException("The module time limit must be positive");
      }
    });
    libraries = Set.copyOf(Objects.requireNonNull(libraries, "libraries"));
  }

  /**
   * Returns a builder whose options start at {@link #DEFAULT}.
   *
   * @return a new builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /** The mode a module is checked in. */
  public enum Mode {
    /** Do not run type inference. Lint warnings are still produced when lint is enabled. */
    NO_CHECK,
    /** Unannotated symbols are {@code any}; the upstream default. */
    NONSTRICT,
    /** Unannotated symbols are inferred. */
    STRICT
  }

  /** The type inference solver to run. */
  public enum Solver {
    /** The solver {@code --solver=old} selects. */
    OLD,
    /** The solver {@code luau-analyze} runs by default. */
    NEW
  }

  /** Builds {@link TypeCheckOptions} one option at a time, starting at {@link #DEFAULT}. */
  public static final class Builder {
    private Mode mode = Mode.NONSTRICT;
    private Solver solver = Solver.NEW;
    private boolean lint = true;
    private Optional<Duration> moduleTimeLimit = Optional.empty();
    private boolean scaleInternalLimits;
    private Set<StandardLibrary> libraries = StandardLibrary.ALL;

    private Builder() {}

    /**
     * Sets the mode every module is checked in.
     *
     * @param mode the mode
     * @return this builder
     */
    public Builder mode(Mode mode) {
      this.mode = mode;
      return this;
    }

    /**
     * Sets the solver to run.
     *
     * @param solver the solver
     * @return this builder
     */
    public Builder solver(Solver solver) {
      this.solver = solver;
      return this;
    }

    /**
     * Sets whether the linter runs.
     *
     * @param lint {@code true} to report lint warnings
     * @return this builder
     */
    public Builder lint(boolean lint) {
      this.lint = lint;
      return this;
    }

    /**
     * Sets how long the type checker may spend on one module.
     *
     * @param moduleTimeLimit the limit, or null for none
     * @return this builder
     */
    public Builder moduleTimeLimit(Duration moduleTimeLimit) {
      this.moduleTimeLimit = Optional.ofNullable(moduleTimeLimit);
      return this;
    }

    /**
     * Sets whether internal complexity limits are scaled down for a module that runs out of its
     * time limit.
     *
     * @param scaleInternalLimits {@code true} to scale them down
     * @return this builder
     */
    public Builder scaleInternalLimits(boolean scaleInternalLimits) {
      this.scaleInternalLimits = scaleInternalLimits;
      return this;
    }

    /**
     * Sets the standard libraries the analysis environment declares.
     *
     * @param libraries the libraries the program runs with
     * @return this builder
     */
    public Builder libraries(Set<StandardLibrary> libraries) {
      this.libraries = libraries;
      return this;
    }

    /**
     * Builds the options.
     *
     * @return the immutable options
     */
    public TypeCheckOptions build() {
      return new TypeCheckOptions(
          mode, solver, lint, moduleTimeLimit, scaleInternalLimits, libraries);
    }
  }
}
