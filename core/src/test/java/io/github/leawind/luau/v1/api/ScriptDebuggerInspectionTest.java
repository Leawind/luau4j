package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.compile.CompileOptions;
import io.github.leawind.luau.v1.api.debug.DebugFrame;
import io.github.leawind.luau.v1.api.debug.DebugFrameInfo;
import io.github.leawind.luau.v1.api.debug.DebugFunction;
import io.github.leawind.luau.v1.api.debug.DebugOpaque;
import io.github.leawind.luau.v1.api.debug.DebugThread;
import io.github.leawind.luau.v1.api.debug.DebugVariable;
import io.github.leawind.luau.v1.api.debug.PauseInfo;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.value.LuauNil;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import io.github.leawind.luau.v1.api.value.LuauTable;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ScriptDebuggerInspectionTest {
  private static final String LOCALS_MODULE = "debug/inspect-locals";
  private static final String LOCALS_PROGRAM =
      """
      return {
          run = function(): number
              local value = 41
              local step = math.max(1, 0)
              value += step
              return value
          end,
      }
      """;

  private static final String FRAMES_MODULE = "debug/inspect-frames";
  private static final String FRAMES_PROGRAM =
      """
      return {
          run = function(base: number, suffix: string): number
              local function add(delta: number): number
                  return base + delta
              end
              return add(1)
          end,
      }
      """;

  private static final String COROUTINE_MODULE = "debug/inspect-coroutine";
  private static final String COROUTINE_PROGRAM =
      """
      return {
          run = function(): number
              local worker = coroutine.create(function()
                  local inner = 40
                  inner += 2
                  return inner
              end)
              local ok, result = coroutine.resume(worker)
              if not ok then
                  error(result)
              end
              return result
          end,
      }
      """;

  private static final String VALUES_MODULE = "debug/inspect-values";
  private static final String VALUES_PROGRAM =
      """
      return {
          run = function(): number
              local plain = {label = "x"}
              local instance = setmetatable({value = 1}, {__index = function(): number return 0 end})
              local callback = function(): number return 1 end
              local worker = coroutine.create(function() end)
              local total = #plain.label + instance.value + callback() + #coroutine.status(worker)
              return total
          end,
      }
      """;

  @Test
  void readsAndWritesLocals() {
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(5, instance.debugger().setBreakpoint(LOCALS_MODULE, 5).resolvedLine());

      var paused =
          assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));
      assertEquals(5, paused.pauseInfo().location().line());

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      DebugFrame frame = debugger.frames(thread).get(0);

      assertEquals(
          List.of("value", "step"),
          debugger.locals(frame).stream().map(DebugVariable::name).toList());
      assertEquals(
          Optional.of(new DebugVariable("value", new LuauNumber(41))), debugger.local(frame, 1));
      assertEquals(
          Optional.of(new DebugVariable("step", new LuauNumber(1))), debugger.local(frame, 2));
      assertEquals(Optional.empty(), debugger.local(frame, 3));

      assertTrue(debugger.setLocal(frame, 1, new LuauNumber(100)));
      assertFalse(debugger.setLocal(frame, 99, new LuauNumber(0)));
      assertEquals(
          Optional.of(new DebugVariable("value", new LuauNumber(100))), debugger.local(frame, 1));

      assertEquals(
          List.of(new LuauNumber(101)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());

      assertThrows(IllegalStateException.class, () -> debugger.locals(frame));
      assertThrows(IllegalStateException.class, debugger::threads);
    }
  }

  @Test
  void readsArgumentsAndUpvalues() {
    try (CompiledChunk chunk = compile(FRAMES_MODULE, FRAMES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(4, instance.debugger().setBreakpoint(FRAMES_MODULE, 4).resolvedLine());

      assertInstanceOf(
          ExecutionResult.Paused.class, instance.invokeExport("run", List.of(new LuauNumber(42))));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      List<DebugFrame> frames = debugger.frames(thread);
      DebugFrame addFrame = frames.get(0);
      DebugFrame runFrame = frames.get(1);

      assertEquals(
          Optional.of(new DebugVariable("delta", new LuauNumber(1))),
          debugger.argument(addFrame, 1));
      assertEquals(Optional.empty(), debugger.argument(addFrame, 2));
      assertEquals(
          List.of("delta"),
          debugger.arguments(addFrame).stream().map(DebugVariable::name).toList());
      assertEquals(
          Optional.of(new DebugVariable("base", new LuauNumber(42))),
          debugger.argument(runFrame, 1));
      assertEquals(
          Optional.of(new DebugVariable("suffix", LuauNil.INSTANCE)),
          debugger.argument(runFrame, 2));

      DebugFunction add = debugger.frameInfo(addFrame).orElseThrow().function();
      assertEquals(1, add.upvalueCount());
      assertEquals(
          Optional.of(new DebugVariable("base", new LuauNumber(42))), debugger.upvalue(add, 1));
      assertEquals(Optional.empty(), debugger.upvalue(add, 2));

      assertTrue(debugger.setUpvalue(add, 1, new LuauNumber(100)));
      assertEquals(
          Optional.of(new DebugVariable("base", new LuauNumber(100))), debugger.upvalue(add, 1));
      assertFalse(debugger.setUpvalue(add, 2, new LuauNumber(0)));

      assertEquals(
          List.of(new LuauNumber(101)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void reportsFrameInformationAndStackDepth() {
    try (CompiledChunk chunk = compile(FRAMES_MODULE, FRAMES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(FRAMES_MODULE, 4);
      assertInstanceOf(
          ExecutionResult.Paused.class, instance.invokeExport("run", List.of(new LuauNumber(42))));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      assertSame(
          thread,
          debugger.threads().stream().filter(DebugThread::paused).findFirst().orElseThrow());
      assertEquals(0, thread.pauseIndex());
      assertTrue(thread.paused());
      assertEquals(DebugThread.Status.BREAK, thread.status());

      int depth = debugger.stackDepth(thread);
      assertEquals(2, depth);
      assertEquals(depth, debugger.frames(thread).size());
      assertEquals(Optional.empty(), debugger.frame(thread, depth));
      assertThrows(IllegalArgumentException.class, () -> debugger.frame(thread, -1));

      DebugFrame frame = debugger.frames(thread).get(0);
      DebugFrameInfo info = debugger.frameInfo(frame).orElseThrow();
      assertEquals("Lua", info.what());
      assertEquals(3, info.definedLine());
      assertEquals(4, info.currentLine());
      assertEquals(1, info.parameterCount());
      assertEquals(1, info.upvalueCount());
      assertFalse(info.vararg());
      assertFalse(info.customExecution());
      assertFalse(info.inCustomExecution());
      assertTrue(info.protoId() > 0);
      assertTrue(info.bytecodeId() >= 0);
      assertTrue(info.source().contains(FRAMES_MODULE));
      assertTrue(info.shortSource().contains(FRAMES_MODULE));
      assertEquals(1, info.function().upvalueCount());
      assertSame(info.function(), debugger.frameInfo(frame).orElseThrow().function());
      assertEquals(0, frame.level());
      assertSame(thread, frame.thread());
    }
  }

  @Test
  void enumeratesCoroutinesWhilePaused() {
    try (CompiledChunk chunk = compile(COROUTINE_MODULE, COROUTINE_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(5, instance.debugger().setBreakpoint(COROUTINE_MODULE, 5).resolvedLine());

      var paused =
          assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));
      assertEquals(5, paused.pauseInfo().location().line());

      ScriptDebugger debugger = instance.debugger();
      List<DebugThread> threads = debugger.threads();
      DebugThread worker =
          threads.stream().filter(thread -> thread.pauseIndex() == 0).findFirst().orElseThrow();
      DebugThread root =
          threads.stream().filter(thread -> thread.pauseIndex() == 1).findFirst().orElseThrow();

      assertEquals(DebugThread.Status.BREAK, worker.status());
      assertEquals(DebugThread.Status.BREAK, root.status());
      assertEquals(1, worker.stackDepth());
      assertEquals(1, debugger.stackDepth(worker));
      assertSame(worker, debugger.pausedThread().orElseThrow());

      DebugFrame workerFrame = debugger.frames(worker).get(0);
      assertEquals(
          Optional.of(new DebugVariable("inner", new LuauNumber(40))),
          debugger.local(workerFrame, 1));
      assertEquals(5, debugger.frameInfo(workerFrame).orElseThrow().currentLine());

      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void formatsDebugTraceWithModuleAndLine() {
    try (CompiledChunk chunk = compile(COROUTINE_MODULE, COROUTINE_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(COROUTINE_MODULE, 5);
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      String trace = debugger.debugTrace(debugger.pausedThread().orElseThrow());
      assertTrue(trace.contains(COROUTINE_MODULE), trace);
      assertTrue(trace.contains(":5"), trace);

      DebugThread root =
          debugger.threads().stream()
              .filter(thread -> thread.pauseIndex() == 1)
              .findFirst()
              .orElseThrow();
      String rootTrace = debugger.debugTrace(root);
      assertTrue(rootTrace.contains(COROUTINE_MODULE), rootTrace);
      assertTrue(rootTrace.lines().count() >= trace.lines().count());
    }
  }

  @Test
  void placesBreakpointOnClosure() {
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(LOCALS_MODULE, 5);
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      DebugFunction run =
          debugger.frameInfo(debugger.frames(thread).get(0)).orElseThrow().function();
      assertEquals(6, debugger.setBreakpoint(run, 6));

      var pausedAtFunctionBreakpoint =
          assertInstanceOf(ExecutionResult.Paused.class, debugger.resume());
      assertEquals(PauseInfo.Reason.BREAKPOINT, pausedAtFunctionBreakpoint.pauseInfo().reason());
      assertEquals(6, pausedAtFunctionBreakpoint.pauseInfo().location().line());

      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void runsHookOnSuspendedCoroutine() {
    try (CompiledChunk chunk = compile(COROUTINE_MODULE, COROUTINE_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(COROUTINE_MODULE, 5);
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread worker = debugger.pausedThread().orElseThrow();
      AtomicInteger calls = new AtomicInteger();
      DebugFrameInfo[] seen = new DebugFrameInfo[1];

      debugger.callHook(
          worker,
          frame -> {
            calls.incrementAndGet();
            assertEquals(0, frame.level());
            assertSame(worker, frame.thread());
            seen[0] = debugger.frameInfo(frame).orElseThrow();
            assertThrows(IllegalStateException.class, debugger::resume);
            assertThrows(IllegalStateException.class, () -> debugger.callHook(worker, inner -> {}));
          });

      assertEquals(1, calls.get());
      assertEquals(DebugThread.Status.BREAK, worker.status());
      assertTrue(seen[0].currentLine() > 0);

      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void stepsRawSingleStepSwitch() {
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(LOCALS_MODULE, 5);
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      debugger.setSingleStep(thread, true);

      var stepped = assertInstanceOf(ExecutionResult.Paused.class, debugger.resume());
      assertEquals(PauseInfo.Reason.STEP, stepped.pauseInfo().reason());
      assertTrue(stepped.pauseInfo().location().line() >= 5);

      debugger.setSingleStep(debugger.pausedThread().orElseThrow(), false);
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void readsValuesAcrossTheDataBoundary() {
    try (CompiledChunk chunk = compile(VALUES_MODULE, VALUES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(7, instance.debugger().setBreakpoint(VALUES_MODULE, 7).resolvedLine());

      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugFrame frame = debugger.frames(debugger.pausedThread().orElseThrow()).get(0);
      assertEquals(7, debugger.frameInfo(frame).orElseThrow().currentLine());
      assertEquals(
          List.of("plain", "instance", "callback", "worker"),
          debugger.locals(frame).stream().map(DebugVariable::name).toList());

      assertEquals(
          Optional.of(new DebugVariable("plain", LuauTable.of("label", new LuauString("x")))),
          debugger.local(frame, 1));
      DebugOpaque opaque =
          assertInstanceOf(DebugOpaque.class, debugger.local(frame, 2).orElseThrow().value());
      assertEquals("table", opaque.typeName());
      assertFalse(opaque.description().isEmpty());
      assertInstanceOf(DebugFunction.class, debugger.local(frame, 3).orElseThrow().value());
      DebugThread worker =
          assertInstanceOf(DebugThread.class, debugger.local(frame, 4).orElseThrow().value());
      assertEquals(DebugThread.Status.OK, worker.status());
      assertEquals(0, worker.stackDepth());
    }
  }

  @Test
  void rejectsHandlesAfterExecutionContinues() {
    try (CompiledChunk chunk = compile(FRAMES_MODULE, FRAMES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.debugger().setBreakpoint(FRAMES_MODULE, 4);
      assertInstanceOf(
          ExecutionResult.Paused.class, instance.invokeExport("run", List.of(new LuauNumber(42))));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      DebugFrame frame = debugger.frames(thread).get(0);
      DebugFunction function = debugger.frameInfo(frame).orElseThrow().function();

      assertInstanceOf(ExecutionResult.Completed.class, debugger.resume());

      assertEquals(
          "Script instance is not paused",
          assertThrows(IllegalStateException.class, () -> debugger.debugTrace(thread))
              .getMessage());
      assertThrows(IllegalStateException.class, () -> debugger.local(frame, 1));
      assertThrows(IllegalStateException.class, () -> debugger.upvalue(function, 1));
      assertThrows(IllegalStateException.class, () -> debugger.setBreakpoint(function, 5));
      assertThrows(IllegalStateException.class, () -> debugger.callHook(thread, hook -> {}));
    }
  }

  private static CompiledChunk compile(String moduleName, String source) {
    // The debugger reads local and upvalue names, which only debug level 2 emits.
    var compilation =
        LuauRuntime.compile(moduleName, source, CompileOptions.builder().debugLevel(2).build());
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }
}
