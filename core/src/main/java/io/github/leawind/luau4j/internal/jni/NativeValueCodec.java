package io.github.leawind.luau4j.internal.jni;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.value.HandleRegistry;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauBuffer;
import io.github.leawind.luau4j.v1.api.value.LuauBufferRef;
import io.github.leawind.luau4j.v1.api.value.LuauByteString;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauHandle;
import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauNil;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import io.github.leawind.luau4j.v1.api.value.LuauVector;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public final class NativeValueCodec {
  static final int TABLE_KIND = 6;
  static final int FUNCTION_KIND = 8;
  static final int REFERENCE_KIND = 9;
  static final int TABLE_REFERENCE_KIND = 10;
  static final int BUFFER_REFERENCE_KIND = 11;

  private static final int NIL = 0;
  private static final int BOOLEAN = 1;
  private static final int NUMBER = 2;
  private static final int STRING = 3;
  private static final int BUFFER = 4;
  private static final int TABLE = TABLE_KIND;
  private static final int VECTOR = 7;
  private static final int REFERENCE = REFERENCE_KIND;
  private static final int TABLE_REFERENCE = TABLE_REFERENCE_KIND;
  private static final int BUFFER_REFERENCE = BUFFER_REFERENCE_KIND;
  private static final int MAX_DEPTH = 32;
  private static final int MAX_NODES = 10_000;
  private static final int MAX_STRING_BYTES = 512 * 1024;
  private static final int MAX_BUFFER_BYTES = 1024 * 1024;
  private static final int MAX_TOTAL_BYTES = 1024 * 1024;

  private NativeValueCodec() {}

  /**
   * Decodes values that left a VM.
   *
   * @param values the encoded values
   * @param handles the reference registry of the VM they left
   * @return the values, in order
   */
  public static List<LuauValue> fromNativeValues(NativeValue[] values, HandleRegistry handles) {
    Budget budget = new Budget();
    return Arrays.stream(values).map(value -> fromNativeValue(value, handles, budget, 0)).toList();
  }

  /**
   * Decodes one value that left a VM.
   *
   * @param value the encoded value
   * @param handles the reference registry of the VM it left
   * @return the value
   */
  public static LuauValue fromNativeValue(NativeValue value, HandleRegistry handles) {
    return fromNativeValue(value, handles, new Budget(), 0);
  }

  /**
   * Encodes values that enter a VM.
   *
   * <p>A host function inside a table is encoded as the function itself, so the whole host tree
   * crosses the boundary the same way whether it arrives as an argument, a return value, a module
   * export or an instance global. A handle is encoded as its reference slot, which only the VM that
   * created it can resolve, and a host table carries an identity so that the same host value
   * reaches the VM as the same Luau table.
   *
   * @param values the values a VM is about to receive
   * @param handles the reference registry of that VM
   * @return the encoded values, in order
   * @throws IllegalArgumentException if a value has no representation at the boundary
   * @throws IllegalStateException if a handle is closed, or belongs to another instance
   */
  public static NativeValue[] toNativeValues(
      List<? extends LuauMember> values, HandleRegistry handles) {
    Budget budget = new Budget();
    return values.stream()
        .map(value -> toNativeMember(value, handles, budget, 0))
        .toArray(NativeValue[]::new);
  }

  /**
   * Encodes one value that reaches a VM as a Luau error object.
   *
   * <p>Upstream {@code lua_error} raises any value, so an error value crosses the boundary the way
   * any other value does: a table keeps its metatable and its host functions, and a handle names
   * the VM value it was taken from.
   *
   * @param value the value a host raises
   * @param handles the reference registry of the VM it reaches
   * @return the encoded value
   * @throws NullPointerException if {@code value} is null
   * @throws IllegalArgumentException if the value breaks a boundary limit
   * @throws IllegalStateException if a handle is closed or belongs to another instance
   */
  public static NativeValue toNativeErrorValue(LuauValue value, HandleRegistry handles) {
    return toNativeMember(Objects.requireNonNull(value, "error value"), handles, new Budget(), 0);
  }

  /**
   * Rejects values that would exceed the value boundary when a VM receives them.
   *
   * <p>Only the parts that carry payload count: strings, buffers, vectors, table keys and the
   * tables themselves. A host function is behaviour rather than data and does not count, which is
   * what lets a host tree be configured as a global; a handle names a value the VM already holds
   * and carries no payload of its own.
   *
   * @param values the values a VM is about to receive
   * @throws IllegalArgumentException if a value breaks a boundary limit
   * @throws NullPointerException if a value is null
   */
  public static void requireWithinBoundary(List<? extends LuauMember> values) {
    Budget budget = new Budget();
    for (LuauMember value : values) {
      checkBoundary(value, budget, 0);
    }
  }

  private static void checkBoundary(LuauMember member, Budget budget, int depth) {
    Objects.requireNonNull(member, "member");
    // The native side counts every member it pushes, a handle and a host function included, so the
    // two layers agree on when a transfer is too large.
    budget.visit(depth);
    if (member instanceof LuauHandle || member instanceof HostFunction) {
      return;
    }
    LuauValue value = (LuauValue) member;
    if (value instanceof LuauVector) {
      budget.addVectorBytes();
    } else if (value instanceof LuauString stringValue) {
      budget.addStringBytes(stringValue.value().getBytes(StandardCharsets.UTF_8).length);
    } else if (value instanceof LuauByteString byteString) {
      budget.addStringBytes(byteString.length());
    } else if (value instanceof LuauBuffer bufferValue) {
      budget.addBufferBytes(bufferValue.value().length);
    } else if (value instanceof LuauTable tableValue) {
      for (Map.Entry<LuauValue, LuauMember> entry : tableValue.values().entrySet()) {
        checkBoundary(entry.getKey(), budget, depth + 1);
        checkBoundary(entry.getValue(), budget, depth + 1);
      }
      tableValue.metatable().ifPresent(metatable -> checkBoundary(metatable, budget, depth + 1));
    }
  }

  /** Counts the variable-length payload emitted by a host return value. */
  public static long outputBytes(List<? extends LuauMember> values) {
    long[] total = {0};
    IdentityHashMap<LuauTable, Boolean> metatables = new IdentityHashMap<>();
    for (LuauMember value : values) {
      addOutputBytes(value, total, metatables);
    }
    return total[0];
  }

  private static void addOutputBytes(
      LuauMember member, long[] total, IdentityHashMap<LuauTable, Boolean> metatables) {
    if (member instanceof LuauString string) {
      total[0] = addSaturated(total[0], string.value().getBytes(StandardCharsets.UTF_8).length);
    } else if (member instanceof LuauByteString string) {
      total[0] = addSaturated(total[0], string.length());
    } else if (member instanceof LuauBuffer buffer) {
      total[0] = addSaturated(total[0], buffer.value().length);
    } else if (member instanceof LuauTable table) {
      for (Map.Entry<LuauValue, LuauMember> entry : table.values().entrySet()) {
        addOutputBytes(entry.getKey(), total, metatables);
        addOutputBytes(entry.getValue(), total, metatables);
      }
      table
          .metatable()
          .ifPresent(metatable -> {
            if (metatables.put(metatable, Boolean.TRUE) == null) {
              addOutputBytes(metatable, total, metatables);
            }
          });
    }
  }

  private static long addSaturated(long left, long right) {
    long sum = left + right;
    return sum < 0 || sum < left ? Long.MAX_VALUE : sum;
  }

  private static LuauValue fromNativeValue(
      NativeValue value, HandleRegistry handles, Budget budget, int depth) {
    budget.visit(depth);
    return switch (value.kind()) {
      case NIL -> LuauNil.INSTANCE;
      case BOOLEAN -> new LuauBoolean(value.booleanValue());
      case NUMBER -> new LuauNumber(value.numberValue());
      case STRING -> {
        byte[] bytes = Objects.requireNonNull(value.bytes(), "Native string bytes");
        budget.addStringBytes(bytes.length);
        // A Luau string is a byte string: the text value represents the strings whose bytes are
        // text.
        Optional<LuauString> text = textOf(bytes);
        yield text.isPresent() ? text.get() : new LuauByteString(bytes);
      }
      case BUFFER -> {
        byte[] bytes = Objects.requireNonNull(value.bytes(), "Native buffer bytes");
        budget.addBufferBytes(bytes.length);
        yield new LuauBuffer(bytes);
      }
      case VECTOR -> {
        budget.addVectorBytes();
        yield new LuauVector(value.x(), value.y(), value.z());
      }
      case REFERENCE -> requireHandles(handles).newFunction(requireReference(value));
      case TABLE_REFERENCE -> requireHandles(handles).newTable(requireReference(value));
      case BUFFER_REFERENCE -> requireHandles(handles).newBuffer(requireReference(value));
      case TABLE -> {
        NativeValue[] keys = Objects.requireNonNull(value.keys(), "Native table keys");
        NativeValue[] elements = Objects.requireNonNull(value.elements(), "Native table elements");
        if (keys.length != elements.length) {
          throw new IllegalArgumentException("Native table key/value length mismatch");
        }
        LuauTable.Builder table = LuauTable.builder();
        for (int index = 0; index < keys.length; ++index) {
          LuauValue key = fromNativeValue(keys[index], handles, budget, depth + 1);
          table.entry(key, fromNativeValue(elements[index], handles, budget, depth + 1));
        }
        if (value.metatable() != null) {
          // Only a debug snapshot carries one: a table that reaches the host as data has no
          // metatable, while the debugger copies it so an object stays readable.
          LuauValue metatable = fromNativeValue(value.metatable(), handles, budget, depth + 1);
          if (!(metatable instanceof LuauTable metatableTable)) {
            throw new IllegalArgumentException("A native table metatable must be a table");
          }
          table.metatable(metatableTable);
        }
        yield table.build();
      }
      default ->
          throw new IllegalArgumentException("Unknown native Luau value kind: " + value.kind());
    };
  }

  private static HandleRegistry requireHandles(HandleRegistry handles) {
    if (handles == null) {
      throw new LinkageError(
          "A native value carried a reference out of a VM that is already closed");
    }
    return handles;
  }

  private static long requireReference(NativeValue value) {
    if (value.reference() <= 0) {
      throw new IllegalArgumentException("Native Luau reference slot is missing");
    }
    return value.reference();
  }

  /**
   * Encodes one member.
   *
   * @param member the member to encode
   * @param handles the reference registry of the VM it reaches
   * @param budget the boundary accounting of the transfer
   * @param depth the nesting depth of the value
   */
  private static NativeValue toNativeMember(
      LuauMember member, HandleRegistry handles, Budget budget, int depth) {
    Objects.requireNonNull(member, "member");
    if (member instanceof LuauHandle handle) {
      budget.visit(depth);
      requireUsable(handle, handles);
      return new NativeValue(
          handle instanceof LuauFunction
              ? REFERENCE
              : handle instanceof LuauBufferRef ? BUFFER_REFERENCE : TABLE_REFERENCE,
          false,
          0,
          0,
          0,
          0,
          HandleRegistry.referenceOf(handle),
          0,
          null,
          null,
          null);
    }
    if (member instanceof HostFunction function) {
      budget.visit(depth);
      return new NativeValue(
          FUNCTION_KIND, false, 0, 0, 0, 0, 0, 0, null, null, null, null, function);
    }
    LuauValue value = (LuauValue) member;
    budget.visit(depth);
    if (value instanceof LuauNil) {
      return new NativeValue(NIL, false, 0, 0, 0, 0, 0, 0, null, null, null);
    }
    if (value instanceof LuauBoolean booleanValue) {
      return new NativeValue(BOOLEAN, booleanValue.value(), 0, 0, 0, 0, 0, 0, null, null, null);
    }
    if (value instanceof LuauNumber numberValue) {
      return new NativeValue(NUMBER, false, numberValue.value(), 0, 0, 0, 0, 0, null, null, null);
    }
    if (value instanceof LuauVector vectorValue) {
      budget.addVectorBytes();
      return new NativeValue(
          VECTOR,
          false,
          0,
          vectorValue.x(),
          vectorValue.y(),
          vectorValue.z(),
          0,
          0,
          null,
          null,
          null);
    }
    if (value instanceof LuauString stringValue) {
      byte[] bytes = stringValue.value().getBytes(StandardCharsets.UTF_8);
      budget.addStringBytes(bytes.length);
      return new NativeValue(STRING, false, 0, 0, 0, 0, 0, 0, bytes, null, null);
    }
    if (value instanceof LuauByteString byteString) {
      byte[] bytes = byteString.bytes();
      budget.addStringBytes(bytes.length);
      return new NativeValue(STRING, false, 0, 0, 0, 0, 0, 0, bytes, null, null);
    }
    if (value instanceof LuauBuffer bufferValue) {
      byte[] bytes = bufferValue.value();
      budget.addBufferBytes(bytes.length);
      return new NativeValue(BUFFER, false, 0, 0, 0, 0, 0, 0, bytes, null, null);
    }
    if (value instanceof LuauTable tableValue) {
      NativeValue[] keys = new NativeValue[tableValue.values().size()];
      NativeValue[] elements = new NativeValue[keys.length];
      int index = 0;
      for (Map.Entry<LuauValue, LuauMember> entry : tableValue.values().entrySet()) {
        keys[index] = toNativeMember(entry.getKey(), handles, budget, depth + 1);
        elements[index] = toNativeMember(entry.getValue(), handles, budget, depth + 1);
        ++index;
      }
      return new NativeValue(
          TABLE,
          false,
          0,
          0,
          0,
          0,
          0,
          budget.identityOf(tableValue),
          null,
          elements,
          keys,
          tableValue
              .metatable()
              .map(metatable -> toNativeMember(metatable, handles, budget, depth + 1))
              .orElse(null),
          null);
    }
    throw new IllegalArgumentException("Unsupported Luau value type: " + value.getClass());
  }

  private static void requireUsable(LuauHandle handle, HandleRegistry handles) {
    if (!handle.isValid()) {
      throw new IllegalStateException(
          "A Luau handle was closed or invalidated by a reset of its script instance");
    }
    if (handle.instance() != handles.instance()) {
      throw new IllegalStateException(
          "A Luau handle belongs to the script instance that created it and cannot reach another");
    }
  }

  private static Optional<LuauString> textOf(byte[] bytes) {
    try {
      return Optional.of(
          new LuauString(
              StandardCharsets.UTF_8
                  .newDecoder()
                  .onMalformedInput(CodingErrorAction.REPORT)
                  .onUnmappableCharacter(CodingErrorAction.REPORT)
                  .decode(ByteBuffer.wrap(bytes))
                  .toString()));
    } catch (CharacterCodingException | IllegalArgumentException exception) {
      return Optional.empty();
    }
  }

  private static String decodeUtf8(byte[] bytes, String name) {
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

  /** Accounting for one transfer, including the identity the same host table keeps within it. */
  private static final class Budget {
    private final IdentityHashMap<LuauTable, Integer> identities = new IdentityHashMap<>();
    private int nextIdentity = 1;
    private int nodes;
    private int stringBytes;
    private int bufferBytes;
    private int totalBytes;

    /**
     * Numbers one host table so the VM can give the same value the same Luau table.
     *
     * @param table the table being encoded
     * @return its identity within this transfer, or 0 for a table that does not need one
     */
    int identityOf(LuauTable table) {
      Integer existing = identities.get(table);
      if (existing != null) {
        return existing;
      }
      int identity = nextIdentity++;
      identities.put(table, identity);
      return identity;
    }

    void visit(int depth) {
      if (depth > MAX_DEPTH) {
        throw new IllegalArgumentException("Luau value exceeds maximum depth " + MAX_DEPTH);
      }
      if (++nodes > MAX_NODES) {
        throw new IllegalArgumentException("Luau value exceeds maximum node count " + MAX_NODES);
      }
    }

    void addStringBytes(int count) {
      stringBytes = addBytes("string", stringBytes, count, MAX_STRING_BYTES);
    }

    void addBufferBytes(int count) {
      bufferBytes = addBytes("buffer", bufferBytes, count, MAX_BUFFER_BYTES);
    }

    void addVectorBytes() {
      addTotalBytes(Float.BYTES * 3);
    }

    private int addBytes(String kind, int current, int count, int maximum) {
      if (count < 0 || current > maximum - count) {
        throw new IllegalArgumentException(
            "Luau value exceeds maximum " + kind + " byte count " + maximum);
      }
      addTotalBytes(count);
      return current + count;
    }

    private void addTotalBytes(int count) {
      if (totalBytes > MAX_TOTAL_BYTES - count) {
        throw new IllegalArgumentException(
            "Luau value exceeds maximum total byte count " + MAX_TOTAL_BYTES);
      }
      totalBytes += count;
    }
  }
}
