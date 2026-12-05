package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.ScriptInstance;
import java.lang.ref.Cleaner;

/** The lifetime shared by every handle type: one native reference slot of one VM generation. */
final class HandleState {
  private final LuauHandle owner;
  private final HandleRegistry registry;
  private final long referenceId;
  private final Cleaner.Cleanable cleanable;
  private boolean released;

  HandleState(LuauHandle owner, HandleRegistry registry, long referenceId) {
    this.owner = owner;
    this.registry = registry;
    this.referenceId = referenceId;
    this.cleanable = registry.register(owner, referenceId);
  }

  ScriptInstance instance() {
    return registry.instance();
  }

  HandleRegistry registry() {
    return registry;
  }

  boolean isValid() {
    return !released && registry.isOpen();
  }

  long referenceId() {
    if (!isValid()) {
      throw new IllegalStateException(
          released
              ? "The Luau handle is closed"
              : "The Luau handle was invalidated when its script instance was reset");
    }
    return referenceId;
  }

  void close() {
    if (released) {
      return;
    }
    released = true;
    cleanable.clean();
  }
}
