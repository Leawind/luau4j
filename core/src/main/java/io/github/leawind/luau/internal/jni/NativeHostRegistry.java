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
 * Per-instance Java callback registry used only by JNI.
 *
 * <p>The registry addresses a host function by the path it has in the export table: member names
 * joined by {@code .}, with {@code %}, {@code .}, {@code @} and {@code $} percent-encoded inside a
 * name. A table metatable is addressed from a root of its own, {@code @mt$<identity hash>}, so one
 * metatable is reachable from every table that shares it. A host function that a value carries is
 * addressed from a root of its own, {@code @fn$<sequence>}, so the same function object resolves to
 * the same closure wherever the value puts it. An instance global is addressed under the {@code
 * <global>} module from a root named after the global itself.
 */
public final class NativeHostRegistry {
  private static final System.Logger LOGGER = System.getLogger(NativeHostRegistry.class.getName());
  private static final int COMPLETED = 0;
  private static final int DECLARED_FAILURE = 1;
  private static final int INTERNAL_FAILURE = 2;
  private static final int VALUE_LIMIT = 3;
  private static final int MAX_FUNCTIONS_PER_MODULE = 256;
  private static final String METATABLE_ROOT = "@mt$";
  private static final String GLOBAL_MODULE_NAME = "<global>";

  private final Map<String, LuauTable> moduleExports;
  private final Registrar registrar;

  private NativeHostRegistry(Map<String, LuauTable> moduleExports, Registrar registrar) {
    this.moduleExports = Map.copyOf(moduleExports);
    this.registrar = registrar;
  }

  public static NativeHostRegistry create(List<HostModule> hostModules) {
    Objects.requireNonNull(hostModules, "hostModules");
    Registrar registrar = new Registrar();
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
      if (registrar.registerModule(module.name(), exports) > MAX_FUNCTIONS_PER_MODULE) {
        throw new IllegalArgumentException(
            "Host module "
                + module.name()
                + " exceeds the "
                + MAX_FUNCTIONS_PER_MODULE
                + " function limit");
      }
    }
    return new NativeHostRegistry(moduleExports, registrar);
  }

  /** Called by JNI. Returns null when the module is not registered. */
  public LuauTable exports(byte[] moduleNameUtf8) {
    return moduleExports.get(decodeUtf8(moduleNameUtf8, "module name"));
  }

  /**
   * Registers the metatables and host functions of values that are about to enter a VM.
   *
   * <p>Native code pushes the metatable of each table from the same path roots the export trees
   * use, so its functions have to be known before they are pushed.
   *
   * @param values the values handed to the sandbox
   */
  public void registerValues(List<LuauValue> values) {
    registrar.registerValues(Objects.requireNonNull(values, "values"));
  }

  /**
   * Returns the registry path of a host function that a value carries.
   *
   * <p>The path is assigned once per function object, so a value that carries the same function
   * twice resolves both members to one closure.
   *
   * @param function the host function a value carries
   * @return the path native code pushes the closure from
   */
  public String sharedFunctionPath(HostFunction function) {
    return registrar.sharedFunctionPath(Objects.requireNonNull(function, "function"));
  }

  /**
   * Registers the host functions and metatables that instance globals carry.
   *
   * <p>Native code pushes a global from a root named after the global, so its functions have to be
   * known before the value is pushed.
   *
   * @param globals the values the VM exposes as globals
   */
  public void registerGlobals(Map<String, LuauMember> globals) {
    registrar.registerGlobals(Objects.requireNonNull(globals, "globals"));
  }

  /** Called by JNI. All Java failures are converted before returning to native code. */
  public NativeHostCallResult invoke(
      byte[] moduleNameUtf8,
      byte[] memberPathUtf8,
      NativeValue[] arguments,
      HostCallContext context) {
    Objects.requireNonNull(context, "host call context");
    String moduleName;
    String memberPath;
    List<LuauValue> decoded;
    try {
      moduleName = decodeUtf8(moduleNameUtf8, "module name");
      memberPath = decodeUtf8(memberPathUtf8, "host function path");
      decoded =
          NativeValueCodec.fromNativeValues(Objects.requireNonNull(arguments, "host arguments"));
    } catch (IllegalArgumentException exception) {
      LOGGER.log(System.Logger.Level.ERROR, "Host argument boundary rejected a value", exception);
      return failure(VALUE_LIMIT, "Host value boundary limit exceeded", 0);
    }

    HostFunction function = registrar.function(moduleName, memberPath);
    if (function == null) {
      return failure(INTERNAL_FAILURE, "Host function is not registered", 0);
    }

    long outputBefore = context.outputBytes();
    List<LuauValue> returned;
    try {
      returned =
          List.copyOf(
              Objects.requireNonNull(
                  function.invoke(context, decoded), "Host function returned null"));
    } catch (HostCallException exception) {
      return failure(
          DECLARED_FAILURE,
          exception.getMessage() == null ? "Host call failed" : exception.getMessage(),
          outputDelta(context, outputBefore));
    } catch (Throwable throwable) {
      LOGGER.log(System.Logger.Level.ERROR, "Unexpected Java host function failure", throwable);
      return failure(
          INTERNAL_FAILURE, "Host function failed internally", outputDelta(context, outputBefore));
    }

    long outputBytes = outputDelta(context, outputBefore);
    try {
      NativeValue[] nativeValues =
          NativeValueCodec.toNativeValues(returned, registrar::sharedFunctionPath);
      registrar.registerValues(returned);
      long payloadBytes = NativeValueCodec.outputBytes(returned);
      outputBytes = addSaturated(outputBytes, payloadBytes);
      return new NativeHostCallResult(COMPLETED, nativeValues, null, outputBytes);
    } catch (IllegalArgumentException exception) {
      LOGGER.log(System.Logger.Level.ERROR, "Host return boundary rejected a value", exception);
      return failure(VALUE_LIMIT, "Host value boundary limit exceeded", outputBytes);
    }
  }

  private static long addSaturated(long left, long right) {
    long sum = left + right;
    return sum < 0 || sum < left ? Long.MAX_VALUE : sum;
  }

  private static NativeHostCallResult failure(int status, String message, long outputBytes) {
    return new NativeHostCallResult(
        status, null, message.getBytes(StandardCharsets.UTF_8), outputBytes);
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

  /** Walks host tables once and records every function under the path native code will use. */
  private static final class Registrar {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final String SHARED_ROOT = "@";
    private static final String FUNCTION_ROOT = "@fn$";

    private final Map<String, HostFunction> sharedFunctions = new LinkedHashMap<>();
    private final Map<String, HostFunction> globalFunctions = new LinkedHashMap<>();
    private final Map<String, Map<String, HostFunction>> moduleFunctions = new LinkedHashMap<>();
    private final IdentityHashMap<HostFunction, String> functionPaths = new IdentityHashMap<>();
    private final IdentityHashMap<LuauTable, Boolean> metatables = new IdentityHashMap<>();
    private int functionSequence;

    int registerModule(String moduleName, LuauTable exports) {
      Map<String, HostFunction> functions = new LinkedHashMap<>();
      registerTable("", exports, functions);
      moduleFunctions.put(moduleName, Map.copyOf(functions));
      return functions.size();
    }

    void registerValues(List<LuauValue> values) {
      for (LuauValue value : values) {
        registerValue(value);
      }
    }

    void registerGlobals(Map<String, LuauMember> globals) {
      for (Map.Entry<String, LuauMember> entry : globals.entrySet()) {
        String root = encodeSegment(entry.getKey());
        if (entry.getValue() instanceof HostFunction function) {
          globalFunctions.put(root, function);
        } else if (entry.getValue() instanceof LuauTable table) {
          registerTable(root, table, globalFunctions);
        } else if (entry.getValue() instanceof LuauArray array) {
          registerArray(root, array, globalFunctions);
        }
      }
    }

    String sharedFunctionPath(HostFunction function) {
      String existing = functionPaths.get(function);
      if (existing != null) {
        return existing;
      }
      String path = FUNCTION_ROOT + (++functionSequence);
      functionPaths.put(function, path);
      sharedFunctions.put(path, function);
      return path;
    }

    private void registerValue(LuauValue value) {
      if (value instanceof LuauTable table) {
        for (LuauMember member : table.values().values()) {
          if (member instanceof LuauValue nested) {
            registerValue(nested);
          } else if (member instanceof HostFunction function) {
            sharedFunctionPath(function);
          }
        }
        table.metatable().ifPresent(this::registerMetatable);
      } else if (value instanceof LuauArray array) {
        for (LuauValue element : array.values()) {
          registerValue(element);
        }
      }
    }

    private void registerArray(String path, LuauArray array, Map<String, HostFunction> functions) {
      List<LuauValue> elements = array.values();
      for (int index = 0; index < elements.size(); ++index) {
        LuauValue element = elements.get(index);
        String elementPath = path + ".@[" + (index + 1) + "]";
        if (element instanceof LuauTable table) {
          registerTable(elementPath, table, functions);
        } else if (element instanceof LuauArray nested) {
          registerArray(elementPath, nested, functions);
        }
      }
    }

    HostFunction function(String moduleName, String memberPath) {
      if (memberPath.startsWith(SHARED_ROOT)) {
        return sharedFunctions.get(memberPath);
      }
      if (GLOBAL_MODULE_NAME.equals(moduleName)) {
        return globalFunctions.get(memberPath);
      }
      Map<String, HostFunction> functions = moduleFunctions.get(moduleName);
      return functions == null ? null : functions.get(memberPath);
    }

    private void registerTable(String path, LuauTable table, Map<String, HostFunction> functions) {
      for (Map.Entry<String, LuauMember> entry : table.values().entrySet()) {
        String memberPath = memberPath(path, entry.getKey());
        LuauMember member = entry.getValue();
        if (member instanceof HostFunction function) {
          functions.put(memberPath, function);
        } else if (member instanceof LuauTable child) {
          registerTable(memberPath, child, functions);
        } else if (member instanceof LuauArray array) {
          registerArray(memberPath, array, functions);
        } else if (!(member instanceof LuauValue)) {
          throw new IllegalArgumentException(
              "Unsupported host table member type: " + member.getClass().getName());
        }
      }
      table.metatable().ifPresent(this::registerMetatable);
    }

    private void registerMetatable(LuauTable metatable) {
      if (metatables.put(metatable, Boolean.TRUE) != null) {
        return;
      }
      registerTable(
          METATABLE_ROOT + System.identityHashCode(metatable), metatable, sharedFunctions);
    }

    private static String memberPath(String parent, String key) {
      String segment = encodeSegment(key);
      return parent.isEmpty() ? segment : parent + "." + segment;
    }

    private static String encodeSegment(String key) {
      StringBuilder encoded = new StringBuilder(key.length());
      for (int index = 0; index < key.length(); ++index) {
        char character = key.charAt(index);
        if (character == '%' || character == '.' || character == '@' || character == '$') {
          encoded.append('%').append(HEX[character >> 4]).append(HEX[character & 0xF]);
        } else {
          encoded.append(character);
        }
      }
      return encoded.toString();
    }
  }
}
