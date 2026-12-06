package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.internal.loader.NativePlatform;
import io.github.leawind.luau4j.v1.api.compile.CompilationDiagnostic;
import io.github.leawind.luau4j.v1.api.compile.TypeCheckOptions;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauBuffer;
import io.github.leawind.luau4j.v1.api.value.LuauBufferRef;
import io.github.leawind.luau4j.v1.api.value.LuauByteString;
import io.github.leawind.luau4j.v1.api.value.LuauNil;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauTableRef;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class LuauRuntimeTest {
  /** The mode a check has to run in to report an annotated local that receives the wrong type. */
  private static final TypeCheckOptions STRICT =
      TypeCheckOptions.builder().mode(TypeCheckOptions.Mode.STRICT).build();

  /** Reads what the packaging recorded about the build, so expectations come from the artifact. */
  private static String packagedProperty(String key) {
    try (InputStream stream =
        LuauRuntimeTest.class.getResourceAsStream("/META-INF/luau4j/runtime.properties")) {
      assertNotNull(stream, "runtime.properties must be on the test classpath");
      Properties properties = new Properties();
      properties.load(stream);
      return properties.getProperty(key);
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }

  @Test
  void reportsMatchingRuntimeInformation() {
    RuntimeInfo info = LuauRuntime.info();

    // Every expected value comes from the packaged properties instead of a literal: a hard coded
    // one breaks on every version bump and says nothing about the built native library.
    assertEquals(packagedProperty("luauVersion"), info.luauVersion());
    assertEquals(packagedProperty("luauCommit"), info.luauCommit());
    assertEquals(packagedProperty("jniAbiVersion"), String.valueOf(info.jniAbiVersion()));
    assertEquals(NativePlatform.current().id(), info.nativePlatform());
  }

  @Test
  void compilesAndExecutesPrimitiveValues() {
    var compilation =
        LuauRuntime.compile(
            "模块😀",
            """
            return nil, true, 40 + 2, "你好，Luau"
            """);

    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, chunk.execute());
      assertEquals(
          List.of(
              LuauNil.INSTANCE,
              new LuauBoolean(true),
              new LuauNumber(42),
              new LuauString("你好，Luau")),
          completed.values());
      assertTrue(completed.metrics().peakMemoryBytes() > 0);
      assertTrue(completed.metrics().peakMemoryBytes() >= completed.metrics().currentMemoryBytes());
    }
  }

  @Test
  void returnsCompilationDiagnosticForInvalidSource() {
    var compilation = LuauRuntime.compile("broken", "local =");

    assertFalse(compilation.successful());
    assertTrue(compilation.chunk().isEmpty());
    assertEquals(1, compilation.diagnostics().size());
    CompilationDiagnostic diagnostic = compilation.diagnostics().get(0);
    assertEquals("broken", diagnostic.moduleName());
    assertEquals(CompilationDiagnostic.Stage.COMPILE, diagnostic.stage());
    assertEquals(CompilationDiagnostic.Severity.ERROR, diagnostic.severity());
    assertTrue(diagnostic.code().isEmpty());
    assertEquals(1, diagnostic.sourceRange().startLine());
    assertTrue(diagnostic.message().contains("Expected"), diagnostic::message);
  }

  @Test
  void reportsStructuredSourceRangeForTypeErrors() {
    String source =
        """
        local value: number = 1
        local text: string = "wrong"
        local wrong: number = text
        return wrong
        """;

    var check = LuauRuntime.typecheck("typed-location", source, STRICT);

    assertFalse(check.successful());
    CompilationDiagnostic diagnostic = check.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.TYPE, diagnostic.stage());
    assertEquals(Optional.of("TypeError"), diagnostic.code());
    assertEquals(3, diagnostic.sourceRange().startLine());
    assertEquals(23, diagnostic.sourceRange().startColumn());
    assertEquals(3, diagnostic.sourceRange().endLine());
    assertEquals(27, diagnostic.sourceRange().endColumn());

    // The check reports the error; the compilation of the same source still happens.
    var compilation = LuauRuntime.compile("typed-location", source);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
  }

  @Test
  void diagnosticMessagesDoNotEmbedSourceLocations() {
    var check =
        LuauRuntime.typecheck(
            "typed-message",
            """
            local count: number = "not a number"
            return count
            """,
            STRICT);

    assertFalse(check.successful());
    CompilationDiagnostic diagnostic = check.diagnostics().get(0);
    assertFalse(diagnostic.message().matches("(?s)^\\d+:\\d+: .*"), diagnostic::message);
    assertEquals(1, diagnostic.sourceRange().startLine());
  }

  @Test
  void reportsTheLineOfACompileStageFailure() {
    // Every local is used and initialized from a call the compiler cannot fold, so the chunk really
    // needs more registers than the 200 the compiler allows; unused locals are eliminated instead.
    StringBuilder source = new StringBuilder();
    for (int index = 0; index < 201; ++index) {
      source.append("local value").append(index).append(" = os.clock()\n");
    }
    source.append("return {");
    for (int index = 0; index < 201; ++index) {
      source.append(index == 0 ? "" : ", ").append("value").append(index);
    }
    source.append("}\n");

    var compilation = LuauRuntime.compile("compile-limit", source.toString());

    assertFalse(compilation.successful());
    CompilationDiagnostic diagnostic = compilation.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.COMPILE, diagnostic.stage());
    // The compiler reports the last local as the place it ran out of registers.
    assertEquals(201, diagnostic.sourceRange().startLine());
    assertTrue(diagnostic.message().contains("Out of local registers"), diagnostic::message);
  }

  @Test
  void compilesSourceTheTypeCheckRejects() {
    String source =
        """
        local count: number = "not a number"
        return count
        """;

    var compilation = LuauRuntime.compile("typed", source);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, chunk.execute());
      assertEquals(List.of(new LuauString("not a number")), completed.values());
    }

    var check = LuauRuntime.typecheck("typed", source, STRICT);
    assertFalse(check.successful());
    CompilationDiagnostic diagnostic = check.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.TYPE, diagnostic.stage());
    assertTrue(diagnostic.message().contains("number"), diagnostic::message);
  }

  @Test
  void compilesUnannotatedSourceWithoutACheck() {
    var compilation =
        LuauRuntime.compile(
            "unannotated",
            """
            local state = {}
            function state.add(left, right)
                return left + right
            end
            state.missing = state.missing or 0
            return state.add(40, 2)
            """);

    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }
  }

  @Test
  void returnsStructuredRuntimeFailure() {
    var compilation = LuauRuntime.compile("failure", "error('预期错误😀')");
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var failure = assertInstanceOf(ExecutionResult.RuntimeFailed.class, chunk.execute());
      assertTrue(failure.message().contains("预期错误😀"));
      assertTrue(failure.metrics().peakMemoryBytes() > 0);
    }
  }

  @Test
  void sandboxDoesNotExposeProcessExecution() {
    var compilation = LuauRuntime.compile("sandbox", "return (os :: any).execute");
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, chunk.execute());
      assertEquals(List.of(LuauNil.INSTANCE), completed.values());
    }
  }

  @Test
  void closedChunkCannotExecute() {
    CompiledChunk chunk = LuauRuntime.compile("main", "return 1").chunk().orElseThrow();
    chunk.close();

    assertEquals(
        "Compiled chunk is closed",
        assertThrows(IllegalStateException.class, chunk::execute).getMessage());
    chunk.close();
  }

  @Test
  void stopsInfiniteLoopAtInterruptCheckLimit() {
    var compilation = LuauRuntime.compile("interrupt-limit", "while true do end");
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofSeconds(5), 1_000)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.INTERRUPT_CHECKS, exceeded.kind());
      assertEquals(1_001, exceeded.metrics().interruptChecks());
    }
  }

  @Test
  void stopsInfiniteLoopAtRuntimeLimit() {
    var compilation = LuauRuntime.compile("runtime-limit", "while true do end");
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofNanos(1), Long.MAX_VALUE)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.RUNTIME, exceeded.kind());
      assertTrue(exceeded.metrics().interruptChecks() > 0);
    }
  }

  @Test
  void stopsAllocationAtVmMemoryLimit() {
    var compilation =
        LuauRuntime.compile(
            "memory-limit",
            """
            local values = {}
            while true do
                table.insert(values, buffer.create(4096))
            end
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofSeconds(10), Long.MAX_VALUE)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.MEMORY, exceeded.kind());
      assertTrue(exceeded.metrics().peakMemoryBytes() <= 64L * 1024 * 1024);
    }
  }

  @Test
  void persistentInstancesKeepStateWithoutSharingIt() {
    var compilation =
        LuauRuntime.compile(
            "persistent",
            """
            counter = (counter or 0) + 1
            return counter
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance first = chunk.createInstance();
        ScriptInstance second = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Completed.class, first.execute()).values());
      assertEquals(
          List.of(new LuauNumber(2)),
          assertInstanceOf(ExecutionResult.Completed.class, first.execute()).values());
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Completed.class, second.execute()).values());
    }
  }

  @Test
  void aFailedExecutionKeepsTheInstanceUsable() {
    var compilation =
        LuauRuntime.compile(
            "failing-once",
            """
            --!nocheck
            if failures == nil then
                failures = 1
                error('boom')
            end
            return failures
            """);
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
      assertFalse(instance.isFaulted());
      // The failure reset the thread but kept the VM: the global written before error() survives,
      // so the chunk takes the other branch instead of failing again.
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
      instance.reset();
      assertFalse(instance.isFaulted());
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
    }
  }

  @Test
  void rejectsHeapLimitsOutsideTheSupportedRange() {
    assertEquals(
        "VM memory limit must be positive and at most 1073741824 bytes",
        assertThrows(IllegalArgumentException.class, () -> new InstanceConfig(0)).getMessage());
    assertEquals(
        "VM memory limit must be positive and at most 1073741824 bytes",
        assertThrows(
                IllegalArgumentException.class,
                () -> new InstanceConfig(InstanceConfig.MAX_MEMORY_BYTES + 1))
            .getMessage());

    // lua_newstate takes any allocator, so a small heap is a decision for the host, not a limit
    // this runtime imposes.
    assertEquals(1024L * 1024, new InstanceConfig(1024L * 1024).maxMemoryBytes());
    assertEquals(
        InstanceConfig.MAX_MEMORY_BYTES,
        new InstanceConfig(InstanceConfig.MAX_MEMORY_BYTES).maxMemoryBytes());
  }

  @Test
  void runsAChunkInASmallHeap() {
    var compilation = LuauRuntime.compile("small", "return 1 + 1");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(new InstanceConfig(1024L * 1024))) {
      assertEquals(
          List.of(new LuauNumber(2)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void initializesAndInvokesRootExports() {
    var compilation =
        LuauRuntime.compile(
            "exports",
            """
            local total = 0
            return {
                add = function(left: number, right: number): number
                    return left + right
                end,
                accumulate = function(value: number): number
                    total += value
                    return total
                end,
                echo = function(value: string): string
                    return value
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var initialized = assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      // Initialization reports the export table instead of adopting it.
      assertEquals(1, initialized.values().size(), initialized::toString);
      assertInstanceOf(LuauTable.class, initialized.values().get(0));
      instance.bindExports(0);

      var sum =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.invokeExport("add", List.of(new LuauNumber(20), new LuauNumber(22))));
      assertEquals(List.of(new LuauNumber(42)), sum.values());

      assertEquals(
          List.of(new LuauNumber(3)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.invokeExport("accumulate", List.of(new LuauNumber(3))))
              .values());
      assertEquals(
          List.of(new LuauNumber(7)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.invokeExport("accumulate", List.of(new LuauNumber(4))))
              .values());
      assertEquals(
          List.of(new LuauString("你好😀")),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.invokeExport("echo", List.of(new LuauString("你好😀"))))
              .values());
    }
  }

  @Test
  void roundTripsNestedSafeValuesThroughExportCalls() {
    var compilation =
        LuauRuntime.compile(
            "structured-values",
            """
            return {
                echo = function(value)
                    return value
                end,
                create = function()
                    return {
                        ["键😀"] = "值",
                        items = {1, true, ""},
                        payload = buffer.fromstring("\\0Luau"),
                    }
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    LuauValue input =
        LuauTable.of(
            Map.of(
                "键😀\0",
                new LuauString("值😀"),
                "items",
                LuauTable.sequence(
                    List.of(new LuauNumber(1), new LuauBoolean(false), new LuauString(""))),
                "empty",
                new LuauBuffer(new byte[0]),
                "emptyArray",
                LuauTable.sequence(List.of()),
                "emptyTable",
                LuauTable.of(Map.of()),
                "mixedKeys",
                LuauTable.builder()
                    .field("name", new LuauString("mixed"))
                    .entry(new LuauNumber(7), new LuauBoolean(true))
                    .entry(new LuauBoolean(false), new LuauString("boolean key"))
                    .build(),
                "payload",
                new LuauBuffer(new byte[] {0, 1, -1})));

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var echoed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("echo", List.of(input)));
      LuauTable echoedTable = assertInstanceOf(LuauTable.class, echoed.values().get(0));
      assertEquals(new LuauString("值😀"), echoedTable.field("键😀 ").orElseThrow());
      assertEquals(
          LuauTable.sequence(
              List.of(new LuauNumber(1), new LuauBoolean(false), new LuauString(""))),
          echoedTable.field("items").orElseThrow());
      assertArrayEquals(
          new byte[] {0, 1, -1},
          assertInstanceOf(LuauBufferRef.class, echoedTable.field("payload").orElseThrow())
              .bytes());
      assertArrayEquals(
          new byte[0],
          assertInstanceOf(LuauBufferRef.class, echoedTable.field("empty").orElseThrow()).bytes());

      var created =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("create", List.of()));
      LuauTable createdTable = assertInstanceOf(LuauTable.class, created.values().get(0));
      assertEquals(new LuauString("值"), createdTable.field("键😀").orElseThrow());
      assertEquals(
          LuauTable.sequence(List.of(new LuauNumber(1), new LuauBoolean(true), new LuauString(""))),
          createdTable.field("items").orElseThrow());
      assertArrayEquals(
          new byte[] {0, 'L', 'u', 'a', 'u'},
          assertInstanceOf(LuauBufferRef.class, createdTable.field("payload").orElseThrow())
              .bytes());
    }
  }

  @Test
  void aStringOfBytesWithoutTextCrossesAsAByteString() {
    var compilation =
        LuauRuntime.compile(
            "binary-string",
            """
            --!nocheck
            return {run = function()
                return string.char(255, 0, 128)
            end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("run", List.of()));
      assertEquals(
          List.of(new LuauByteString(new byte[] {(byte) 0xff, 0, (byte) 0x80})),
          completed.values());
    }
  }

  @Test
  void rejectsReturnValuesThatHaveNoRepresentation() {
    assertStructuredValueFailure(
        "thread-key",
        """
        return {run = function()
            return {[coroutine.running()] = "not allowed"}
        end}
        """,
        "thread");
  }

  @Test
  void cyclicAndSelfReferencingValuesCrossAsReferences() {
    var compilation =
        LuauRuntime.compile(
            "cyclic-value",
            """
            --!nocheck
            return {run = function()
                local root = {name = "root"}
                root.self = root
                local child = {parent = root}
                root.child = child
                return root
            end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("run", List.of()));
      LuauTable root = assertInstanceOf(LuauTable.class, completed.values().get(0));
      assertEquals(new LuauString("root"), root.field("name").orElseThrow());
      // The entry that would close the cycle is a handle to the table itself.
      LuauTableRef self = assertInstanceOf(LuauTableRef.class, root.field("self").orElseThrow());
      assertEquals(new LuauString("root"), self.get(new LuauString("name")));
      LuauTable child = assertInstanceOf(LuauTable.class, root.field("child").orElseThrow());
      LuauTableRef parent =
          assertInstanceOf(LuauTableRef.class, child.field("parent").orElseThrow());
      assertEquals(new LuauString("root"), parent.get(new LuauString("name")));
    }
  }

  @Test
  void reportsNestedReturnValueBudgetAsLimitExceeded() {
    var compilation =
        LuauRuntime.compile(
            "deep-value",
            """
            return {run = function()
                local root = {}
                local current = root
                for _ = 1, 34 do
                    local child = {}
                    current.child = child
                    current = child
                end
                return root
            end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class, instance.invokeExport("run", List.of()));
      assertEquals(ExecutionResult.LimitExceeded.Kind.VALUE_CODEC, exceeded.kind());
      assertTrue(exceeded.message().contains("depth"));
      assertFalse(instance.isFaulted());
      assertInstanceOf(
          ExecutionResult.LimitExceeded.class, instance.invokeExport("run", List.of()));
    }
  }

  @Test
  void handsABufferBackAsAHandleInsteadOfCopyingItsBytes() {
    var compilation =
        LuauRuntime.compile(
            "large-return-value",
            """
            return {run = function()
                return buffer.create(1024 * 1024 + 1)
            end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      // A buffer is a reference upstream, so even a buffer beyond the data budget crosses as the
      // value the VM holds rather than as a copy of its bytes.
      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("run", List.of()));
      assertEquals(1, completed.values().size());
      var buffer = assertInstanceOf(LuauBufferRef.class, completed.values().get(0));
      assertEquals(1024 * 1024 + 1, buffer.length());
    }
  }

  @Test
  void rejectsOversizedJavaValuesBeforeEnteringTheVm() {
    var compilation =
        LuauRuntime.compile(
            "input-limit",
            """
            return {echo = function(value) return value end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertThrows(
          IllegalArgumentException.class,
          () -> instance.invokeExport("echo", List.of(new LuauBuffer(new byte[1024 * 1024 + 1]))));
      assertFalse(instance.isFaulted());
    }
  }

  private void assertStructuredValueFailure(
      String chunkName, String source, String expectedMessage) {
    var compilation = LuauRuntime.compile(chunkName, source);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("run", List.of()));
      assertTrue(failure.message().contains(expectedMessage), failure::message);
      assertFalse(instance.isFaulted());
      // The rejected value reset the thread; the same export runs again instead of the VM dying.
      var again =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("run", List.of()));
      assertTrue(again.message().contains(expectedMessage), again::message);
    }
  }
}
