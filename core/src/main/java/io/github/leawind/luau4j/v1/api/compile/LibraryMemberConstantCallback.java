package io.github.leawind.luau4j.v1.api.compile;

/**
 * Supplies the constant value of a member of a global library while a program compiles.
 *
 * <p>The compiler calls this for a {@code library.member} expression whose constant value it cannot
 * resolve itself, then folds the value the callback sets into the bytecode. A callback that sets
 * nothing leaves the member unresolved. The callback runs on the thread that compiles, may be
 * called many times for one compilation, and receives a {@link CompileConstant} that is valid only
 * for the duration of the call.
 *
 * <p>A callback that throws aborts the compilation and the exception reaches the caller of {@code
 * compile}.
 */
@FunctionalInterface
public interface LibraryMemberConstantCallback {
  /**
   * Sets the constant value of one library member.
   *
   * @param library the global name of the library
   * @param member the member name inside that library
   * @param constant the value holder to set; it must not be retained after the callback returns
   */
  void apply(String library, String member, CompileConstant constant);
}
