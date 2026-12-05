package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.internal.jni.NativeBindings;
import io.github.leawind.luau4j.v1.api.ScriptInstance;
import java.lang.ref.Cleaner;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The reference registry of one VM generation.
 *
 * <p>Native code keeps every handle value in a reference slot of the VM; this class owns the Java
 * side of that lifetime. Releasing a slot needs the VM, so it may only run on the thread that owns
 * the instance: a release requested from any other thread (including the cleaner thread that fires
 * when a handle becomes unreachable) is queued and performed by the next call that runs on the
 * owner thread.
 *
 * <p>A registry is closed when its VM goes away, which happens when the instance is reset or
 * closed. A closed registry never touches its VM again, so a stale registry can never reach a freed
 * one.
 */
public final class HandleRegistry {
  /** Releases the reference of a handle the host dropped without closing it. */
  private static final Cleaner CLEANER = Cleaner.create();

  private final long nativeHandle;
  private final ScriptInstance instance;
  private final Thread ownerThread;
  private final Queue<Long> pendingReleases = new ConcurrentLinkedQueue<>();
  private volatile boolean open = true;

  /**
   * Creates the registry of one VM.
   *
   * @param nativeHandle the native instance handle of that VM
   * @param instance the instance that VM belongs to
   * @param ownerThread the thread that owns the instance
   */
  public HandleRegistry(long nativeHandle, ScriptInstance instance, Thread ownerThread) {
    this.nativeHandle = nativeHandle;
    this.instance = instance;
    this.ownerThread = ownerThread;
  }

  /**
   * Returns the instance whose VM this registry belongs to.
   *
   * @return the owning instance
   */
  public ScriptInstance instance() {
    return instance;
  }

  /**
   * Returns a registry that belongs to no VM.
   *
   * <p>An execution that closes its VM as it returns keeps no handle, so it binds this one: a
   * handle that arrives anyway reports itself unusable instead of naming a freed VM.
   *
   * @return a registry whose VM is already gone
   */
  public static HandleRegistry detached() {
    HandleRegistry registry = new HandleRegistry(0, null, Thread.currentThread());
    registry.close();
    return registry;
  }

  /**
   * Wraps a function reference as a host-visible handle.
   *
   * @param referenceId the native reference slot
   * @return the handle
   */
  public LuauFunction newFunction(long referenceId) {
    return new LuauFunction(this, referenceId);
  }

  /**
   * Wraps a table reference as a host-visible handle.
   *
   * @param referenceId the native reference slot
   * @return the handle
   */
  public LuauTableRef newTable(long referenceId) {
    return new LuauTableRef(this, referenceId);
  }

  /**
   * Wraps a buffer reference as a host-visible handle.
   *
   * @param referenceId the native reference slot
   * @return the handle
   */
  public LuauBufferRef newBuffer(long referenceId) {
    return new LuauBufferRef(this, referenceId);
  }

  /**
   * Returns whether the VM this registry belongs to is still the current one.
   *
   * @return {@code true} until the owning instance is reset or closed
   */
  public boolean isOpen() {
    return open;
  }

  /** Marks this registry closed; the releases still queued are dropped with the VM. */
  public void close() {
    open = false;
    pendingReleases.clear();
  }

  /**
   * Queues the release of one reference slot.
   *
   * <p>The caller guarantees that the slot is released at most once.
   *
   * @param referenceId the native reference slot
   */
  void release(long referenceId) {
    if (!open) {
      return;
    }
    pendingReleases.add(referenceId);
    drain();
  }

  /**
   * Releases every queued reference slot.
   *
   * <p>Only the owner thread may reach the VM, so a call from any other thread leaves the queue in
   * place.
   */
  public void drain() {
    if (!open || pendingReleases.isEmpty() || Thread.currentThread() != ownerThread) {
      return;
    }
    Long referenceId;
    while ((referenceId = pendingReleases.poll()) != null) {
      NativeBindings.releaseReference(nativeHandle, referenceId);
    }
  }

  /**
   * Registers the cleaner that releases {@code handle}'s slot once the host drops the handle.
   *
   * @param handle the handle to watch
   * @param referenceId the native reference slot
   * @return the cleanable the handle closes explicitly
   */
  Cleaner.Cleanable register(LuauHandle handle, long referenceId) {
    return CLEANER.register(handle, new Release(this, referenceId));
  }

  /**
   * Returns the native reference slot a handle names.
   *
   * <p>Internal to the value codec: a handle reaches a VM only as this slot, and only the VM that
   * created it can resolve one.
   *
   * @param handle the handle
   * @return the reference slot of that handle
   * @throws IllegalStateException if the handle is not usable any more
   */
  public static long referenceOf(LuauHandle handle) {
    if (handle instanceof LuauFunction function) {
      return function.referenceSlot();
    }
    if (handle instanceof LuauBufferRef buffer) {
      return buffer.referenceSlot();
    }
    return ((LuauTableRef) handle).referenceSlot();
  }

  /** Releases one slot from the cleaner thread. */
  private record Release(HandleRegistry registry, long referenceId) implements Runnable {
    @Override
    public void run() {
      registry.release(referenceId);
    }
  }
}
