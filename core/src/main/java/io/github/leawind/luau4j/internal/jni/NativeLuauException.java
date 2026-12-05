package io.github.leawind.luau4j.internal.jni;

/**
 * Reports a failure the native boundary raised because a request could not be served.
 *
 * <p>It is an {@link IllegalStateException}: the request was well formed, and the state of the
 * instance, the handle or the table is what rejected it. A host caller sees this type when it
 * reaches the boundary directly, such as a write to a read-only table.
 */
public final class NativeLuauException extends IllegalStateException {
  private static final long serialVersionUID = 1L;

  public NativeLuauException(String message) {
    super(message);
  }
}
