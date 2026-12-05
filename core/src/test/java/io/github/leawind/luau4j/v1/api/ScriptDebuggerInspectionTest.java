package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.compile.CompileOptions;
import io.github.leawind.luau4j.v1.api.debug.DebugFrame;
import io.github.leawind.luau4j.v1.api.debug.DebugFrameInfo;
import io.github.leawind.luau4j.v1.api.debug.DebugFunction;
import io.github.leawind.luau4j.v1.api.debug.DebugOpaque;
import io.github.leawind.luau4j.v1.api.debug.DebugThread;
import io.github.leawind.luau4j.v1.api.debug.DebugVariable;
import io.github.leawind.luau4j.v1.api.debug.PauseInfo;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauNil;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import java.util.ArrayList;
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
      instance.bindExports(0);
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

      assertEquals(Optional.of("value"), debugger.setLocal(frame, 1, new LuauNumber(100)));
      assertEquals(Optional.empty(), debugger.setLocal(frame, 99, new LuauNumber(0)));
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
      instance.bindExports(0);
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

      assertEquals(Optional.of("base"), debugger.setUpvalue(add, 1, new LuauNumber(100)));
      assertEquals(
          Optional.of(new DebugVariable("base", new LuauNumber(100))), debugger.upvalue(add, 1));
      assertEquals(Optional.empty(), debugger.setUpvalue(add, 2, new LuauNumber(0)));

      assertEquals(
          List.of(new LuauNumber(101)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void argumentsBeyondTheDeclaredParametersCarryNoName() {
    String module = "debug/inspect-varargs";
    String program =
        """
        return {
            run = function(...: any): number
                local extra = 41
                local total = extra + 1
                return total
            end,
        }
        """;
    try (CompiledChunk chunk = compile(module, program);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(module, 5).resolvedLine());

      assertInstanceOf(
          ExecutionResult.Paused.class,
          instance.invokeExport("run", List.of(new LuauNumber(7), new LuauNumber(8))));

      ScriptDebugger debugger = instance.debugger();
      DebugFrame frame = debugger.frames(debugger.pausedThread().orElseThrow()).get(0);
      // The frame declares no parameter, and the upstream lua_getargument reports no name, so an
      // extra argument must not borrow the name of a local the frame happens to hold.
      assertEquals(
          Optional.of(new DebugVariable("", new LuauNumber(7))), debugger.argument(frame, 1));
      assertEquals(
          Optional.of(new DebugVariable("", new LuauNumber(8))), debugger.argument(frame, 2));
      assertEquals(
          List.of("", ""), debugger.arguments(frame).stream().map(DebugVariable::name).toList());
    }
  }

  @Test
  void writesAClosureHandleBackIntoTheProgram() {
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(LOCALS_MODULE, 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugFrame frame = debugger.frames(debugger.pausedThread().orElseThrow()).get(0);
      DebugFunction closure = debugger.frameInfo(frame).orElseThrow().function();

      // Writing a closure into a local is what the upstream lua_setlocal accepts; the frame then
      // fails to add it, which is the program's own reaction to the value it now holds.
      assertEquals(Optional.of("value"), debugger.setLocal(frame, 1, closure));
      var failed = assertInstanceOf(ExecutionResult.RuntimeFailed.class, debugger.resume());
      assertTrue(failed.message().contains("attempt to"), failed::message);
    }
  }

  @Test
  void refusesToWriteACoroutineHandle() {
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(LOCALS_MODULE, 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread paused = debugger.pausedThread().orElseThrow();
      DebugFrame frame = debugger.frames(paused).get(0);
      // Upstream has no primitive that pushes an existing coroutine onto a stack, so a handle
      // cannot
      // be written back into the program.
      assertThrows(IllegalArgumentException.class, () -> debugger.setLocal(frame, 1, paused));
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void reportsFrameInformationAndStackDepth() {
    try (CompiledChunk chunk = compile(FRAMES_MODULE, FRAMES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
      instance.bindExports(0);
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
      instance.bindExports(0);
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
      instance.bindExports(0);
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
      instance.bindExports(0);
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
  void readsTheFrameOfAYieldedCoroutine() {
    String module = "debug/inspect-yielded";
    String program =
        """
        return {
            run = function(): number
                local worker = coroutine.create(function(): number
                    local marker = 1
                    coroutine.yield(marker)
                    return marker
                end)
                local ok, value = coroutine.resume(worker)
                local total = 40
                total += 2
                return total
            end,
        }
        """;
    try (CompiledChunk chunk = compile(module, program);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(10, instance.debugger().setBreakpoint(module, 10).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread yielded =
          debugger.threads().stream()
              .filter(thread -> thread.status() == DebugThread.Status.YIELD)
              .findFirst()
              .orElseThrow(() -> new AssertionError("the program left no coroutine at a yield"));
      assertEquals(yielded.stackDepth(), debugger.stackDepth(yielded));
      // A coroutine suspended by a yield keeps its saved instruction pointer on the instruction it
      // is about to run, so the frame reads have to travel through lua_callhook to report the yield
      // line rather than the line after it.
      DebugFrameInfo nativeFrame = debugger.frameInfo(new DebugFrame(yielded, 0)).orElseThrow();
      assertEquals("C", nativeFrame.what(), nativeFrame::toString);
      assertEquals(-1, nativeFrame.currentLine(), nativeFrame::toString);
      DebugFrameInfo info = debugger.frameInfo(new DebugFrame(yielded, 1)).orElseThrow();
      assertEquals(5, info.currentLine(), info::toString);
      assertTrue(info.source().contains(module), info::toString);

      debugger.clearBreakpoints();
      assertInstanceOf(ExecutionResult.Completed.class, debugger.resume());
    }
  }

  @Test
  void raisesAnErrorInsideTheProtectedCallThatStopped() {
    String module = "debug/inspect-resume-error-inline";
    String program =
        """
        return {
            run = function(): string
                local ok, message = pcall(function(): number
                    local marker = 1
                    marker += 1
                    return marker
                end)
                if ok then
                    return "resumed: " .. tostring(message)
                end
                return tostring(message)
            end,
        }
        """;
    try (CompiledChunk chunk = compile(module, program);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(module, 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.debugger().resumeError(new LuauString("stop here")));
      LuauString message = assertInstanceOf(LuauString.class, completed.values().get(0));
      assertEquals("stop here", message.value());
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void aHookThatThrowsLeavesThePauseUsable() {
    try (CompiledChunk chunk = compile(COROUTINE_MODULE, COROUTINE_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(COROUTINE_MODULE, 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread worker =
          debugger.threads().stream()
              .filter(thread -> thread.status() == DebugThread.Status.BREAK)
              .findFirst()
              .orElseThrow(() -> new AssertionError("the program stopped no coroutine"));

      // The hook runs inside the VM; a failure stays there instead of leaving an exception pending
      // for the calls the hook performs after it returns.
      assertDoesNotThrow(() ->
          debugger.callHook(
              worker,
              frame -> {
                throw new IllegalStateException("hook failed");
              }));
      assertDoesNotThrow(() -> debugger.callHook(worker, frame -> assertEquals(0, frame.level())));
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, debugger.resume()).values());
    }
  }

  @Test
  void raisesAnErrorIntoThePausedProgram() {
    String module = "debug/inspect-resume-error";
    String program =
        """
        return {
            run = function(): string
                local worker = coroutine.create(function(): number
                    local marker = 1
                    marker += 1
                    return marker
                end)
                local ok, message = coroutine.resume(worker)
                if ok then
                    return "resumed: " .. tostring(message)
                end
                return tostring(message)
            end,
        }
        """;
    try (CompiledChunk chunk = compile(module, program);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(5, instance.debugger().setBreakpoint(module, 5).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      // lua_resumeerror raises the value in the coroutine that stopped, so the program's own
      // coroutine.resume sees it the way it sees an error Luau raised.
      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, debugger.resumeError(new LuauString("stop here")));
      LuauString message = assertInstanceOf(LuauString.class, completed.values().get(0));
      assertTrue(message.value().contains("stop here"), message::toString);
      assertFalse(instance.isFaulted());

      // The instance kept its coroutine, so the next invocation still runs; the worker now reaches
      // the breakpoint again, so the breakpoint is released first.
      debugger.clearBreakpoints();
      assertEquals(
          "resumed: 2",
          assertInstanceOf(
                  LuauString.class,
                  assertInstanceOf(
                          ExecutionResult.Completed.class, instance.invokeExport("run", List.of()))
                      .values()
                      .get(0))
              .value());
    }
  }

  @Test
  void stepsRawSingleStepSwitch() {
    List<Long> stepThreads = new ArrayList<>();
    List<Integer> stepLines = new ArrayList<>();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void debugStep(long threadId, int currentLine) {
            stepThreads.add(threadId);
            stepLines.add(currentLine);
          }
        };
    try (CompiledChunk chunk = compile(LOCALS_MODULE, LOCALS_PROGRAM);
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder()
                    .maxMemoryBytes(64L * 1024 * 1024)
                    .hostCallbacks(callbacks)
                    .build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      instance.debugger().setBreakpoint(LOCALS_MODULE, 5);
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugThread thread = debugger.pausedThread().orElseThrow();
      debugger.setSingleStep(thread, true);

      var stepped = assertInstanceOf(ExecutionResult.Paused.class, debugger.resume());
      assertEquals(PauseInfo.Reason.STEP, stepped.pauseInfo().reason());
      assertTrue(stepped.pauseInfo().location().line() >= 5);

      // The step hook reports the line of each instruction, and the instruction that paused last is
      // the one the pause stands on.
      assertFalse(stepLines.isEmpty(), "the single step reported no debugHook event");
      assertEquals(
          List.of(thread.id()), stepThreads.stream().distinct().toList(), stepThreads::toString);
      assertEquals(
          stepped.pauseInfo().location().line(),
          stepLines.get(stepLines.size() - 1),
          stepLines::toString);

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
      instance.bindExports(0);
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
      // A table that carries a metatable arrives as data: its own entries plus the metatable's.
      LuauTable instanceTable =
          assertInstanceOf(LuauTable.class, debugger.local(frame, 2).orElseThrow().value());
      assertEquals(new LuauNumber(1), instanceTable.field("value").orElseThrow());
      assertInstanceOf(
          LuauFunction.class,
          instanceTable.metatable().orElseThrow().field("__index").orElseThrow());
      DebugFunction callback =
          assertInstanceOf(DebugFunction.class, debugger.local(frame, 3).orElseThrow().value());
      // A closure read as a value carries the identity of the prototype it was compiled from, the
      // pair protoId/bytecodeId a debugger matches closures by.
      assertTrue(callback.protoId() > 0, callback::toString);
      assertTrue(callback.bytecodeId() >= 0, callback::toString);
      assertEquals(0, callback.upvalueCount(), callback::toString);
      DebugThread worker =
          assertInstanceOf(DebugThread.class, debugger.local(frame, 4).orElseThrow().value());
      assertEquals(DebugThread.Status.OK, worker.status());
      assertEquals(0, worker.stackDepth());
    }
  }

  @Test
  void distinguishesOpaqueValuesByTheirIdentity() {
    String program =
        """
        return {
            run = function(): number
                local first = setmetatable({}, {})
                first.self = first
                local second = setmetatable({}, {})
                second.self = second
                local total = #first + #second
                return total
            end,
        }
        """;
    try (CompiledChunk chunk = compile(VALUES_MODULE, program);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(8, instance.debugger().setBreakpoint(VALUES_MODULE, 8).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.invokeExport("run", List.of()));

      ScriptDebugger debugger = instance.debugger();
      DebugFrame frame = debugger.frames(debugger.pausedThread().orElseThrow()).get(0);
      List<DebugVariable> locals = debugger.locals(frame);
      DebugOpaque first =
          assertInstanceOf(
              DebugOpaque.class,
              locals.stream()
                  .filter(variable -> variable.name().equals("first"))
                  .findFirst()
                  .orElseThrow(() -> new AssertionError(locals.toString()))
                  .value());
      DebugOpaque second =
          assertInstanceOf(
              DebugOpaque.class,
              locals.stream()
                  .filter(variable -> variable.name().equals("second"))
                  .findFirst()
                  .orElseThrow(() -> new AssertionError(locals.toString()))
                  .value());
      assertEquals("table", first.typeName());
      // The upstream lua_topointer address tells two values of one type apart.
      assertTrue(first.identity() != 0, first::toString);
      assertTrue(second.identity() != 0, second::toString);
      assertFalse(first.equals(second), first + " and " + second);
    }
  }

  @Test
  void rejectsHandlesAfterExecutionContinues() {
    try (CompiledChunk chunk = compile(FRAMES_MODULE, FRAMES_PROGRAM);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
