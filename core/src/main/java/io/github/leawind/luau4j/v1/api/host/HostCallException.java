package io.github.leawind.luau4j.v1.api.host;

import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.Objects;
import java.util.Optional;

/**
 * An expected host failure that is safe to report to Luau code.
 *
 * <p>Throwing one from a {@link HostFunction} raises a Luau error, so the script observes a normal
 * script error and may catch it with {@code pcall}. Any other throwable is reported as an internal
 * host failure and keeps its details on the Java side.
 *
 * <p>A failure reports either a message or an error value. An error value reaches the script as the
 * error object itself: the script catches exactly the value the host raised, and the VM adds no
 * script location to it. A failure that reports only a message behaves as before, and the VM
 * prefixes that message with the script location.
 *
 * <p>An error value reaches the script as itself, like any other value: {@code nil}, booleans,
 * numbers, strings, vectors, buffers, tables (with their metatable and their host functions) and
 * the handles {@link io.github.leawind.luau4j.v1.api.value.LuauFunction} and {@link
 * io.github.leawind.luau4j.v1.api.value.LuauTableRef}. Upstream {@code lua_error} raises any value,
 * so the value is raised rather than described. Only a value that cannot cross the boundary at all,
 * such as one beyond the value-codec limits, falls back to the message.
 */
public final class HostCallException extends Exception {
  private static final long serialVersionUID = 1L;

  // A value is not part of the serialized form: a serialized exception keeps its message only.
  private final transient LuauValue errorValue;

  /**
   * Creates a host failure whose message is reported to Luau.
   *
   * @param message the message Luau code receives
   */
  public HostCallException(String message) {
    this(message, null, null);
  }

  /**
   * Creates a host failure whose message is reported to Luau while the cause stays on the Java
   * side.
   *
   * @param message the message Luau code receives
   * @param cause the Java-side cause, which is not exposed to Luau
   */
  public HostCallException(String message, Throwable cause) {
    this(message, null, cause);
  }

  private HostCallException(String message, LuauValue errorValue, Throwable cause) {
    super(message, cause);
    this.errorValue = errorValue;
  }

  /**
   * Creates a host failure that raises {@code errorValue} in Luau as it is.
   *
   * <p>The script catches the value itself rather than a message about it, so a host can report a
   * structured failure such as a table describing what went wrong.
   *
   * @param message the message Luau code receives when the value has no representation at the
   *     boundary, and the description that stays on the Java side otherwise
   * @param errorValue the value the script receives as the error object
   * @return the host failure
   * @throws NullPointerException if {@code errorValue} is null
   */
  public static HostCallException withValue(String message, LuauValue errorValue) {
    return new HostCallException(message, Objects.requireNonNull(errorValue, "errorValue"), null);
  }

  /**
   * Creates a host failure that raises {@code errorValue} in Luau as it is while the cause stays on
   * the Java side.
   *
   * @param message the message Luau code receives when the value has no representation at the
   *     boundary, and the description that stays on the Java side otherwise
   * @param errorValue the value the script receives as the error object
   * @param cause the Java-side cause, which is not exposed to Luau
   * @return the host failure
   * @throws NullPointerException if {@code errorValue} is null
   */
  public static HostCallException withValue(String message, LuauValue errorValue, Throwable cause) {
    return new HostCallException(message, Objects.requireNonNull(errorValue, "errorValue"), cause);
  }

  /**
   * Returns the value the script receives as the error object.
   *
   * @return the error value, or empty when this failure reports only a message
   */
  public Optional<LuauValue> errorValue() {
    return Optional.ofNullable(errorValue);
  }
}
