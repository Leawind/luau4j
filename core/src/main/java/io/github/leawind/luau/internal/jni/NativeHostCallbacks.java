package io.github.leawind.luau.internal.jni;

import io.github.leawind.luau.v1.api.runtime.HostCallbacks;

/**
 * Entry points the native library calls for a {@link HostCallbacks} hook.
 *
 * <p>Every hook crosses the boundary through this class, so a throwable the host lets escape is
 * caught and logged here, on the Java side, instead of staying pending for the next JNI call or
 * unwinding through the VM. A failed hook reads as its empty default; {@link #interrupt} reads as
 * an interrupt, because a hook that cannot answer cannot decline to stop the script.
 */
public final class NativeHostCallbacks {
  private static final System.Logger LOGGER = System.getLogger(NativeHostCallbacks.class.getName());

  private NativeHostCallbacks() {}

  public static boolean interrupt(HostCallbacks callbacks, int gcState) {
    try {
      return callbacks.interrupt(gcState);
    } catch (Throwable throwable) {
      log("interrupt", throwable);
      return true;
    }
  }

  public static void userthread(HostCallbacks callbacks, boolean created, long threadId) {
    try {
      callbacks.userthread(created, threadId);
    } catch (Throwable throwable) {
      log("userthread", throwable);
    }
  }

  public static void debugBreak(HostCallbacks callbacks) {
    try {
      callbacks.debugBreak();
    } catch (Throwable throwable) {
      log("debugBreak", throwable);
    }
  }

  public static void debugStep(HostCallbacks callbacks) {
    try {
      callbacks.debugStep();
    } catch (Throwable throwable) {
      log("debugStep", throwable);
    }
  }

  public static void debugInterrupt(HostCallbacks callbacks) {
    try {
      callbacks.debugInterrupt();
    } catch (Throwable throwable) {
      log("debugInterrupt", throwable);
    }
  }

  public static void debugProtectedError(HostCallbacks callbacks) {
    try {
      callbacks.debugProtectedError();
    } catch (Throwable throwable) {
      log("debugProtectedError", throwable);
    }
  }

  public static void beforeResume(HostCallbacks callbacks) {
    try {
      callbacks.beforeResume();
    } catch (Throwable throwable) {
      log("beforeResume", throwable);
    }
  }

  public static void afterResume(HostCallbacks callbacks) {
    try {
      callbacks.afterResume();
    } catch (Throwable throwable) {
      log("afterResume", throwable);
    }
  }

  public static void allocated(
      HostCallbacks callbacks,
      long block,
      long oldSize,
      long newSize,
      int memCat,
      int tt,
      int tag) {
    try {
      callbacks.allocated(block, oldSize, newSize, memCat, tt, tag);
    } catch (Throwable throwable) {
      log("allocated", throwable);
    }
  }

  public static void freed(HostCallbacks callbacks, long block) {
    try {
      callbacks.freed(block);
    } catch (Throwable throwable) {
      log("freed", throwable);
    }
  }

  public static int atomId(HostCallbacks callbacks, String value) {
    try {
      return callbacks.atomId(value);
    } catch (Throwable throwable) {
      log("atomId", throwable);
      return -1;
    }
  }

  public static void finalizerAttached(HostCallbacks callbacks, long threadId) {
    try {
      callbacks.finalizerAttached(threadId);
    } catch (Throwable throwable) {
      log("finalizerAttached", throwable);
    }
  }

  private static void log(String hook, Throwable throwable) {
    LOGGER.log(System.Logger.Level.WARNING, "Luau host callback " + hook + " failed", throwable);
  }
}
