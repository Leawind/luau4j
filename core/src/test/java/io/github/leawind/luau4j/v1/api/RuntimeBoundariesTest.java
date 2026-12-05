package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostCallContext;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBuffer;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class RuntimeBoundariesTest {
  private static final int ERROR_MESSAGE_LIMIT = 64 * 1024;

  @Test
  void protectedCallCannotSwallowExecutionLimit() throws Exception {
    assertChildStopsAtLimit("pcall");
    assertChildStopsAtLimit("xpcall");
  }

  @Test
  void hostAccumulatesMetricsToShareOneBudgetAcrossCalls() {
    HostModule host =
        new HostModule(
            "boundary/host@1",
            "return (nil :: any) :: { next: () -> number }",
            () ->
                LuauTable.of(
                    Map.of(
                        "next",
                        (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/host@1")
                host.next()
                host.next()
                return {
                    cast = function()
                        host.next()
                        return 1
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var budget = new ExecutionBudget(Duration.ofSeconds(1), 1_000_000, 2, 1024);
      var initialized =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.initialize(HostCallContext.empty(), budget));
      instance.bindExports(0);
      assertEquals(2, initialized.metrics().hostCalls());

      var remaining = budget.remainingAfter(initialized.metrics()).orElseThrow();
      assertEquals(0, remaining.maxHostCalls());

      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport("cast", List.of(), HostCallContext.empty(), remaining));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_CALLS, exceeded.kind());
      assertEquals(3, initialized.metrics().plus(exceeded.metrics()).hostCalls());
    }
  }

  @Test
  void hostReturnPayloadCountsTowardOutputBudget() {
    HostModule host =
        new HostModule(
            "boundary/host@1",
            "return (nil :: any) :: { large: () -> string }",
            () ->
                LuauTable.of(
                    Map.of(
                        "large",
                        (HostFunction)
                            (context, arguments) -> List.of(new LuauString("x".repeat(1024))))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/host@1")
                return { run = function() return host.large() end }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var result =
          instance.invokeExport(
              "run",
              List.of(),
              HostCallContext.empty(),
              new ExecutionBudget(Duration.ofSeconds(1), 1_000_000, 10, 1));
      var exceeded = assertInstanceOf(ExecutionResult.LimitExceeded.class, result);
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_OUTPUT, exceeded.kind());
      assertEquals(1024, exceeded.metrics().hostOutputBytes());
    }
  }

  @Test
  void savedTablesKeepTheirKeysAcrossExportCalls() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local saved
                return {
                    save = function(value) saved = value end,
                    get = function() return saved end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      instance.invokeExport("save", List.of(LuauTable.sequence(List.of())));
      var empty =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("get", List.of()));
      assertEquals(List.of(LuauTable.sequence(List.of())), empty.values());

      instance.reset();
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      instance.invokeExport(
          "save", List.of(LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(3)))));
      var saved =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("get", List.of()));
      assertEquals(
          List.of(LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(3)))),
          saved.values());
    }
  }

  @Test
  void idleDebuggerRequestsDoNotLeakIntoTheNextInvocation() {
    var compilation = LuauRuntime.compile("main", "return { run = function() return 1 end }");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      instance.debugger().requestPause();
      instance.debugger().requestTerminate();
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertInstanceOf(ExecutionResult.Completed.class, instance.invokeExport("run", List.of()));
    }
  }

  @Test
  void resumingAPausedInvocationReportsItsWholeUsage() {
    HostModule host =
        new HostModule(
            "boundary/host@1",
            "return (nil :: any) :: { next: () -> number }",
            () ->
                LuauTable.of(
                    Map.of(
                        "next",
                        (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/host@1")
                host.next()
                return {
                    run = function()
                        host.next()
                        local marker = 1
                        return marker + host.next()
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(7, instance.debugger().setBreakpoint("main", 7).resolvedLine());

      var budget = new ExecutionBudget(Duration.ofSeconds(1), 1_000_000, 1, 1024);
      var paused =
          assertInstanceOf(
              ExecutionResult.Paused.class,
              instance.invokeExport("run", List.of(), HostCallContext.empty(), budget));
      assertEquals(1, paused.metrics().hostCalls());

      var exceeded =
          assertInstanceOf(ExecutionResult.LimitExceeded.class, instance.debugger().resume());
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_CALLS, exceeded.kind());
      assertEquals(2, exceeded.metrics().hostCalls());
    }
  }

  @Test
  void runtimeErrorMessagesAreBounded() {
    var compilation = LuauRuntime.compile("main", "error(string.rep('界', 2 * 1024 * 1024))");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var failure = assertInstanceOf(ExecutionResult.RuntimeFailed.class, chunk.execute());
      // The text is cut at a UTF-8 boundary and nothing is appended, so what survives is exactly a
      // prefix of the message Luau produced.
      assertFalse(failure.message().contains("[truncated]"), failure::message);
      assertFalse(failure.message().contains("\uFFFD"), failure::message);
      assertTrue(
          failure.message().getBytes(StandardCharsets.UTF_8).length <= ERROR_MESSAGE_LIMIT,
          () -> "error message was " + failure.message().length() + " characters");
      assertTrue(
          failure.message().chars().anyMatch(character -> character == '\u754C'), failure::message);
    }
  }

  @Test
  void protectedCallsCannotSwallowHostCallLimit() {
    HostModule host =
        new HostModule(
            "boundary/host@1",
            "return (nil :: any) :: { next: () -> number }",
            () ->
                LuauTable.of(
                    Map.of(
                        "next",
                        (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/host@1")
                return {
                    run = function()
                        local ok = pcall(function()
                            while true do
                                host.next()
                            end
                        end)
                        return ok
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "run",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 10_000_000, 3, 4096)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_CALLS, exceeded.kind());
    }
  }

  @Test
  void protectedCallsCannotSwallowHostOutputLimit() {
    HostModule host =
        new HostModule(
            "boundary/host@1",
            "return (nil :: any) :: { large: () -> string }",
            () ->
                LuauTable.of(
                    Map.of(
                        "large",
                        (HostFunction)
                            (context, arguments) -> List.of(new LuauString("x".repeat(256))))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/host@1")
                return {
                    run = function()
                        local ok = pcall(function()
                            while true do
                                host.large()
                            end
                        end)
                        return ok
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "run",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 10_000_000, 1000, 512)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_OUTPUT, exceeded.kind());
    }
  }

  @Test
  void protectedCallsCannotSwallowMemoryLimit() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local kept = {}
                return {
                    run = function()
                        local ok = pcall(function()
                            for index = 1, 200000 do
                                kept[index] = { index }
                            end
                        end)
                        return ok
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(new InstanceConfig(16L * 1024 * 1024))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "run",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(20), 100_000_000, 100, 0)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.MEMORY, exceeded.kind(), exceeded::toString);
    }
  }

  @Test
  void largeStringsRespectMemoryLimitOnlyWhenContentIsUnique() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local kept = {}
                return {
                    identical = function(count)
                        for index = 1, count do
                            kept[index] = string.rep("x", 1024 * 1024)
                        end
                        return #kept[count]
                    end,
                    unique = function(count)
                        for index = 1, count do
                            kept[index] = string.rep(string.format("%08d", index), 131072)
                        end
                        return #kept[count]
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(new InstanceConfig(16L * 1024 * 1024))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var budget = new ExecutionBudget(Duration.ofSeconds(20), 100_000_000, 100, 0);

      // Equal contents collapse onto one VM string, so repeating them cannot exhaust the cap.
      var identical =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.invokeExport(
                  "identical", List.of(new LuauNumber(300)), HostCallContext.empty(), budget));
      assertEquals(List.of(new LuauNumber(1048576)), identical.values());

      // Distinct megabyte strings are real allocations and must hit the cap instead of growing past
      // it.
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "unique", List.of(new LuauNumber(300)), HostCallContext.empty(), budget));
      assertEquals(ExecutionResult.LimitExceeded.Kind.MEMORY, exceeded.kind(), exceeded::toString);
      assertTrue(
          exceeded.metrics().peakMemoryBytes() <= 16L * 1024 * 1024,
          () -> "peak memory exceeded the cap: " + exceeded.metrics().peakMemoryBytes());
    }
  }

  @Test
  void terminateBreaksOutOfProtectedCall() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    run = function()
                        local ok = pcall(function()
                            local marker = 1
                            return marker
                        end)
                        return ok
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint("main", 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));
      assertInstanceOf(ExecutionResult.Terminated.class, instance.debugger().terminate());
    }
  }

  @Test
  void hostOutputCountsBuffersTablesAndManualCosts() {
    HostModule host =
        new HostModule(
            "boundary/out@1",
            "return (nil :: any) :: { multi: () -> (buffer, {[string]: string}) }",
            () ->
                LuauTable.of(
                    Map.of(
                        "multi",
                        (HostFunction)
                            (context, arguments) -> {
                              context.recordOutputBytes(7);
                              return List.of(
                                  new LuauBuffer(new byte[100]),
                                  LuauTable.of(Map.of("k", new LuauString("v"))));
                            })));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("boundary/out@1")
                return {
                    run = function()
                        local payload, table = host.multi()
                        return buffer.len(payload) + #table.k
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.invokeExport(
                  "run",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 10_000_000, 10, 4096)));
      assertEquals(List.of(new LuauNumber(101)), completed.values());
      assertEquals(100 + 1 + 1 + 7, completed.metrics().hostOutputBytes());
    }
  }

  @Test
  void nestedTablesKeepTheirKeysAcrossExportCalls() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local saved
                return {
                    save = function(value) saved = value end,
                    get = function() return saved end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      var nested =
          LuauTable.sequence(
              List.of(
                  LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(2))),
                  LuauTable.sequence(List.of()),
                  LuauTable.of(Map.of("k", LuauTable.sequence(List.of())))));
      instance.invokeExport("save", List.of(nested));
      var read =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("get", List.of()));
      assertEquals(List.of(nested), read.values());
    }
  }

  @Test
  void aTableFromALongRunOfScriptTablesKeepsItsKeys() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local saved
                return {
                    churn = function()
                        for index = 1, 50 do
                            saved = { index }
                        end
                        return saved
                    end,
                    keep = function(value) saved = value end,
                    get = function() return saved end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      for (int round = 0; round < 40; round++) {
        var churned =
            assertInstanceOf(
                ExecutionResult.Completed.class, instance.invokeExport("churn", List.of()));
        assertEquals(
            List.of(LuauTable.sequence(List.of(new LuauNumber(50)))),
            churned.values(),
            "round " + round);
      }
      instance.invokeExport("keep", List.of(LuauTable.sequence(List.of())));
      var empty =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("get", List.of()));
      assertEquals(List.of(LuauTable.sequence(List.of())), empty.values());
    }
  }

  @Test
  void hostSkipsTheNextCallOnceTheBudgetIsExhausted() {
    var compilation =
        LuauRuntime.compile(
            "main",
            """
            return {
                spin = function()
                    while true do end
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var budget = new ExecutionBudget(Duration.ofMillis(200), Long.MAX_VALUE);
      var initialized =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.initialize(HostCallContext.empty(), budget));
      instance.bindExports(0);

      var remaining = budget.remainingAfter(initialized.metrics()).orElseThrow();
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport("spin", List.of(), HostCallContext.empty(), remaining));
      assertEquals(ExecutionResult.LimitExceeded.Kind.RUNTIME, exceeded.kind());

      var consumed = initialized.metrics().plus(exceeded.metrics());
      // A budget cannot express a zero runtime, so the caller detects exhaustion and skips the
      // next call instead of invoking with an empty remainder.
      assertTrue(budget.remainingAfter(consumed).isEmpty());
    }
  }

  private static void assertChildStopsAtLimit(String protectedCall) throws Exception {
    String classpath = childClasspath();
    Process child =
        new ProcessBuilder(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp",
                classpath,
                RuntimeBoundaryProbe.class.getName(),
                protectedCall)
            .redirectErrorStream(true)
            .start();
    if (!child.waitFor(10, TimeUnit.SECONDS)) {
      child.destroyForcibly();
      child.waitFor(5, TimeUnit.SECONDS);
      throw new AssertionError(protectedCall + " swallowed the execution limit and the child hung");
    }
    String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, child.exitValue(), output);
    assertTrue(output.contains("RESULT=LimitExceeded"), output);
  }

  @Test
  void rejectsAHostTreeBeyondTheNodeBudgetBeforeTheVmExists() {
    List<io.github.leawind.luau4j.v1.api.value.LuauMember> members = new java.util.ArrayList<>();
    for (int index = 0; index < 10_001; index++) {
      members.add((HostFunction) (context, arguments) -> List.of());
    }
    LuauTable hostTree = LuauTable.sequence(members);

    var compilation = LuauRuntime.compile("main", "return 1");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      InstanceConfig config =
          InstanceConfig.builder()
              .maxMemoryBytes(16L * 1024 * 1024)
              .global("host", hostTree)
              .build();
      var rejected =
          assertThrows(IllegalArgumentException.class, () -> chunk.createInstance(config));
      assertTrue(rejected.getMessage().contains("node"), rejected::getMessage);
    }
  }

  private static String childClasspath() {
    ClassLoader loader = RuntimeBoundariesTest.class.getClassLoader();
    if (loader instanceof URLClassLoader urlLoader) {
      return Arrays.stream(urlLoader.getURLs())
          .map(url -> {
            try {
              return url.toURI().getPath();
            } catch (Exception exception) {
              throw new IllegalStateException(exception);
            }
          })
          .collect(Collectors.joining(java.io.File.pathSeparator));
    }
    return System.getProperty("java.class.path");
  }
}
