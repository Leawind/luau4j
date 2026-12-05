package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.runtime.StandardLibrary;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import java.util.List;
import org.junit.jupiter.api.Test;

class InstanceSandboxTest {

  @Test
  void aSandboxedInstanceForbidsLibraryMutation() {
    try (CompiledChunk chunk =
            LuauRuntime.compile("sandbox/library", LIBRARY_PROGRAM).chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("install", List.of()));
      assertTrue(failure.message().contains("readonly"), failure::message);
    }
  }

  @Test
  void anUnsandboxedInstanceKeepsALibraryMutationAcrossCalls() {
    InstanceConfig config = InstanceConfig.builder().sandboxed(false).build();
    try (CompiledChunk chunk =
            LuauRuntime.compile("sandbox/library", LIBRARY_PROGRAM).chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(7)),
          completed(instance.invokeExport("install", List.of())).values());
      assertEquals(
          List.of(new LuauNumber(7)), completed(instance.invokeExport("read", List.of())).values());
    }
  }

  @Test
  void aResetRebuildsTheVmWithTheSamePolicy() {
    InstanceConfig config = InstanceConfig.builder().sandboxed(false).build();
    try (CompiledChunk chunk =
            LuauRuntime.compile("sandbox/library", LIBRARY_PROGRAM).chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(7)),
          completed(instance.invokeExport("install", List.of())).values());

      instance.reset();
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(7)),
          completed(instance.invokeExport("install", List.of())).values());
    }
  }

  @Test
  void anUnsandboxedInstanceWritesTheSharedGlobalTable() {
    InstanceConfig config = InstanceConfig.builder().sandboxed(false).build();
    try (CompiledChunk chunk =
            LuauRuntime.compile("sandbox/globals", GLOBAL_PROGRAM).chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      completed(instance.invokeExport("write", List.of()));
      assertEquals(
          List.of(new LuauNumber(11)),
          completed(instance.invokeExport("read", List.of())).values());
    }
  }

  @Test
  void aSandboxedInstanceCannotWriteTheGlobalTable() {
    try (CompiledChunk chunk =
            LuauRuntime.compile("sandbox/globals", GLOBAL_PROGRAM).chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("write", List.of()));
      assertTrue(failure.message().contains("readonly"), failure::message);
    }
  }

  @Test
  void aLibraryExtensionIsInPlaceBeforeTheSandbox() {
    HostFunction trim =
        (context, arguments) -> List.of(new LuauString(((LuauString) arguments.get(0)).value()));
    InstanceConfig config =
        InstanceConfig.builder().libraryExtension(StandardLibrary.STRING, "trimmed", trim).build();

    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "sandbox/extension",
                    """
                    return {
                        call = function(): string
                            return (string :: any).trimmed("x")
                        end,
                        replace = function(): number
                            (string :: any).extra = 1
                            return 1
                        end,
                    }
                    """)
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauString("x")),
          completed(instance.invokeExport("call", List.of())).values());
      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("replace", List.of()));
      assertTrue(failure.message().contains("readonly"), failure::message);
    }
  }

  @Test
  void aLibraryExtensionCarriesDataAndCanReplaceAMember() {
    InstanceConfig config =
        InstanceConfig.builder()
            .libraryExtension(StandardLibrary.MATH, "halfTau", new LuauNumber(6.25))
            .libraryExtension(
                StandardLibrary.MATH,
                "floor",
                (HostFunction) (context, arguments) -> List.of(new LuauNumber(42)))
            .build();

    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "sandbox/data",
                    """
                    local library = math :: any
                    return {
                        tau = function(): number return library.halfTau end,
                        floor = function(): number return library.floor(2.7) end,
                    }
                    """)
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(6.25)),
          completed(instance.invokeExport("tau", List.of())).values());
      assertEquals(
          List.of(new LuauNumber(42)),
          completed(instance.invokeExport("floor", List.of())).values());
    }
  }

  private static final String LIBRARY_PROGRAM =
      """
      local library = (string :: any)
      return {
          install = function(): number
              library.extra = 7
              return library.extra
          end,
          read = function(): number
              return library.extra
          end,
      }
      """;

  private static final String GLOBAL_PROGRAM =
      """
      --!nocheck
      return {
          write = function(): boolean
              _G.persistent = 11
              return true
          end,
          read = function(): any
              return _G.persistent
          end,
      }
      """;

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
