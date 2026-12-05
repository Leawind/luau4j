package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.ScriptInstance;

/**
 * A handle to a value that lives inside one script instance.
 *
 * <p>A handle is not a copy. It names the value the VM itself holds, so the identity the script
 * sees is preserved in both directions, and whatever the script stores in the value is visible
 * through the handle.
 *
 * <p>A handle keeps its value reachable by the VM. It stays usable until it is {@linkplain #close()
 * closed}, until its instance is {@linkplain ScriptInstance#reset() reset}, or until its instance
 * is closed. A handle that is no longer usable reports {@link #isValid()} as false, and using it
 * fails with an {@link IllegalStateException}.
 *
 * <p>Handles are owned by the thread that owns their instance and are never shared between
 * instances.
 */
public sealed interface LuauHandle extends LuauValue
    permits LuauBufferRef, LuauFunction, LuauTableRef {
  /**
   * Returns the instance whose VM value this handle names.
   *
   * @return the owning instance
   */
  ScriptInstance instance();

  /**
   * Returns whether this handle still names a live VM value.
   *
   * @return {@code true} while the handle can be used
   */
  boolean isValid();

  /**
   * Releases this handle.
   *
   * <p>The VM is told to drop its reference, so the value may be collected once the script no
   * longer reaches it. Closing twice has no effect, and closing a handle that a reset already
   * invalidated has no effect either.
   */
  void close();
}
