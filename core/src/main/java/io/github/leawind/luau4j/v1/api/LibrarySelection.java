package io.github.leawind.luau4j.v1.api;

import io.github.leawind.luau4j.v1.api.runtime.StandardLibrary;
import java.util.Set;

/** Turns a standard library selection into the bit mask the native boundary takes. */
final class LibrarySelection {
  private LibrarySelection() {}

  static int mask(Set<StandardLibrary> libraries) {
    int mask = 0;
    for (StandardLibrary library : libraries) {
      mask |= library.bit();
    }
    return mask;
  }
}
