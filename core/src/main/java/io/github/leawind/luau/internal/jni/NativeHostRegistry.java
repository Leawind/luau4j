package io.github.leawind.luau.internal.jni;

import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.host.HostCallException;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.value.LuauArray;
import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauTable;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Per-instance Java side of the JNI boundary: the export table of every host module the instance
 * may require, and the entry point of every host call.
 *
 * <p>A host function reaches the VM as a closure that carries the function itself, so a call needs
 * no lookup: native code passes the function back here, and this class only converts arguments,
 * enforces the boundary and accounts output.
 */
public final class NativeHostRegistry {
  private static final System.Logger LOGGER = System.getLogger(NativeHostRegistry.class.getName());
  private static final int COMPLETED = 0;
  private static final int DECLARED_FAILURE = 1;
  private static final int INTERNAL_FAILURE = 2;
  private static final int VALUE_LIMIT = 3;
  private static final int MAX_FUNCTIONS_PER_MODULE = 256;

  private final Map<String, LuauTable> moduleExports;

  private NativeHostRegistry(Map<String, LuauTable> moduleExports) {
    this.moduleExports = Map.copyOf(moduleExports);
  }

  public static NativeHostRegistry create(List<HostModule> hostModules) {
    Objects.requireNonNull(hostModules, "hostModules");
    Map<String, LuauTable> moduleExports = new LinkedHashMap<>();
    for (HostModule module : hostModules) {
      Objects.requireNonNull(module, "hostModule");
      LuauTable exports =
          Objects.requireNonNull(
              module.factory().createExports(),
              "Host module factory returned null: " + module.name());
      if (moduleExports.putIfAbsent(module.name(), exports) != null) {
        throw new IllegalArgumentException("Duplicate host module: " + module.name());
      }
      if (countFunctions(exports) > MAX_FUNCTIONS_PER_MODULE) {
        throw new IllegalArgumentException(
            "Host module "
                + module.name()
                + " exceeds the "
                + MAX_FUNCTIONS_PER_MODULE
                + " function limit");
      }
    }
    return new NativeHostRegistry(moduleExports);
  }

  /** Called by JNI. Returns null when the module is not registered. */
  public LuauTable exports(byte[] moduleNameUtf8) {
    return moduleExports.get(decodeUtf8(moduleNameUtf8, "module name"));
  }

  /** Called by JNI. All Java failures are converted before returning to native code. */
  public NativeHostCallResult invoke(
      HostFunction function, NativeValue[] arguments, HostCallContext context) {
    Objects.requireNonNull(function, "host function");
    Objects.requireNonNull(context, "host call context");
    List<LuauValue> decoded;
    try {
      decoded =
          NativeValueCodec.fromNativeValues(Objects.requireNonNull(arguments, "host arguments"));
    } catch (IllegalArgumentException exception) {
      LOGGER.log(System.Logger.Level.ERROR, "Host argument boundary rejected a value", exception);
      return failure(VALUE_LIMIT, "Host value boundary limit exceeded", 0);
    }

    long outputBefore = context.outputBytes();
    List<LuauValue> returned;
    try {
      returned =
          List.copyOf(
              Objects.requireNonNull(
                  function.invoke(context, decoded), "Host function returned null"));
    } catch (HostCallException exception) {
      String message = exception.getMessage() == null ? "Host call failed" : exception.getMessage();
      long outputBytes = outputDelta(context, outputBefore);
      NativeValue errorValue = null;
      LuauValue payload = exception.errorValue().orElse(null);
      if (payload != null) {
        errorValue = encodeErrorValue(payload);
        if (errorValue != null) {
          outputBytes = addSaturated(outputBytes, NativeValueCodec.outputBytes(List.of(payload)));
        }
      }
      return new NativeHostCallResult(
          DECLARED_FAILURE,
          null,
          message.getBytes(StandardCharsets.UTF_8),
          outputBytes,
          errorValue);
    } catch (Throwable throwable) {
      LOGGER.log(System.Logger.Level.ERROR, "Unexpected Java host function failure", throwable);
      return failure(
          INTERNAL_FAILURE, "Host function failed internally", outputDelta(context, outputBefore));
    }

    long outputBytes = outputDelta(context, outputBefore);
    try {
      NativeValue[] nativeValues = NativeValueCodec.toNativeValues(returned);
      long payloadBytes = NativeValueCodec.outputBytes(returned);
      outputBytes = addSaturated(outputBytes, payloadBytes);
      return new NativeHostCallResult(COMPLETED, nativeValues, null, outputBytes);
    } catch (IllegalArgumentException exception) {
      LOGGER.log(System.Logger.Level.ERROR, "Host return boundary rejected a value", exception);
      return failure(VALUE_LIMIT, "Host value boundary limit exceeded", outputBytes);
    }
  }

  private static int countFunctions(LuauTable exports) {
    return countTable(exports, new IdentityHashMap<>());
  }

  private static int countTable(LuauTable table, IdentityHashMap<LuauTable, Boolean> visited) {
    int count = 0;
    for (LuauMember member : table.values().values()) {
      if (member instanceof HostFunction) {
        ++count;
      } else if (member instanceof LuauTable child) {
        count += countTable(child, visited);
      } else if (member instanceof LuauArray array) {
        count += countArray(array, visited);
      }
    }
    LuauTable metatable = table.metatable().orElse(null);
    if (metatable != null && visited.put(metatable, Boolean.TRUE) == null) {
      count += countTable(metatable, visited);
    }
    return count;
  }

  private static int countArray(LuauArray array, IdentityHashMap<LuauTable, Boolean> visited) {
    int count = 0;
    for (LuauValue element : array.values()) {
      if (element instanceof LuauTable child) {
        count += countTable(child, visited);
      } else if (element instanceof LuauArray nested) {
        count += countArray(nested, visited);
      }
    }
    return count;
  }

  private static long addSaturated(long left, long right) {
    long sum = left + right;
    return sum < 0 || sum < left ? Long.MAX_VALUE : sum;
  }

  private static NativeHostCallResult failure(int status, String message, long outputBytes) {
    return new NativeHostCallResult(
        status, null, message.getBytes(StandardCharsets.UTF_8), outputBytes);
  }

  /**
   * Encodes the value a host raises as the error object of a declared failure.
   *
   * <p>An error value crosses the boundary as plain data. A value that has no such representation,
   * or that breaks a boundary limit, falls back to the message, so the script still observes a
   * failure; the reason it could not be raised stays on the Java side.
   */
  private static NativeValue encodeErrorValue(LuauValue errorValue) {
    try {
      return NativeValueCodec.toNativeErrorValue(errorValue);
    } catch (IllegalArgumentException exception) {
      LOGGER.log(
          System.Logger.Level.WARNING,
          "Host error value has no representation at the boundary",
          exception);
      return null;
    }
  }

  private static long outputDelta(HostCallContext context, long before) {
    if (context == null) {
      return 0;
    }
    try {
      return Math.max(0, Math.subtractExact(context.outputBytes(), before));
    } catch (ArithmeticException exception) {
      return Long.MAX_VALUE;
    }
  }

  private static String decodeUtf8(byte[] bytes, String name) {
    Objects.requireNonNull(bytes, name);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException exception) {
      throw new IllegalArgumentException(name + " contains invalid UTF-8", exception);
    }
  }
}
