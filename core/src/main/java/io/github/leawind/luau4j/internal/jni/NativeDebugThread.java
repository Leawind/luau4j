package io.github.leawind.luau4j.internal.jni;

import io.github.leawind.luau4j.v1.api.debug.DebugThread;

/**
 * A coroutine the VM created, as the native debugger sees it.
 *
 * @param id the identifier the native debugger assigned to the thread, which is the identity the VM
 *     callbacks report as well
 * @param status the raw {@code lua_Status} of the thread
 * @param pausedIndex the position of the thread in the paused resume chain, or {@code -1} when it
 *     is not part of the current pause
 * @param stackDepth the number of call frames the thread holds
 */
public record NativeDebugThread(long id, int status, int pausedIndex, int stackDepth) {
  /**
   * Returns the coroutine handle this record describes.
   *
   * @return the handle
   */
  public DebugThread toDebugThread() {
    return new DebugThread(id, DebugThread.Status.valueOf(status), pausedIndex, stackDepth);
  }
}
