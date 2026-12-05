package io.github.leawind.luau4j.v1.api.debug;

import java.util.List;
import java.util.Objects;

/**
 * Immutable debugger state captured when execution leaves the VM in a resumable pause.
 *
 * <p>The paused invocation stays alive until its debugger resumes, steps, terminates or raises an
 * error into it, and the instance rejects every other invocation meanwhile. The reason and the
 * location must not be null.
 *
 * <p>The frame list is the upstream call stack, innermost frame first, and it includes the frames
 * written in native code: they report the source Luau gives them and a line of {@code -1}. The list
 * holds at most 256 frames, so a deeper stack reports the innermost ones and {@link #stackDepth()}
 * tells how many frames the paused program actually holds.
 *
 * @param reason why execution stopped
 * @param location the source location execution stopped at
 * @param stackDepth the number of call frames the paused program holds
 * @param stackFrames the innermost Luau call frames, at most 256 of them
 */
public record PauseInfo(
    Reason reason, SourceLocation location, int stackDepth, List<StackFrame> stackFrames) {
  /** Rejects null arguments, a negative depth and null stack frames. */
  public PauseInfo {
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(location, "location");
    stackFrames = List.copyOf(Objects.requireNonNull(stackFrames, "stackFrames"));
    if (stackDepth < stackFrames.size()) {
      throw new IllegalArgumentException("Paused stack depth must cover every captured frame");
    }
  }

  /** Why execution paused. */
  public enum Reason {
    /** A source breakpoint was reached. */
    BREAKPOINT,
    /** A pause was requested through the debugger. */
    REQUESTED,
    /** A debugger step completed. */
    STEP,
    /** A host callback interrupted the resume at a safepoint. */
    HOST_INTERRUPT
  }
}
