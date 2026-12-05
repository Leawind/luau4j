package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class InstanceModulesTest {

  @Test
  void theRuntimeInstallsItsModuleLoaderByDefault() {
    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "modules/default",
                    "return { kind = function(): string return type(require) end }")
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauString("function")),
          completed(instance.invokeExport("kind", List.of())).values());
    }
  }

  @Test
  void aHostLoaderReplacesTheRuntimeLoader() {
    List<LuauValue> requested = new ArrayList<>();
    InstanceConfig config =
        InstanceConfig.builder()
            .requireLoader(
                (HostFunction)
                    (context, arguments) -> {
                      requested.add(arguments.get(0));
                      return List.of(new LuauString("host-module"));
                    })
            .build();

    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "modules/loader",
                    """
                    local load = require :: any
                    return {
                        load = function(): any
                            return load("unregistered")
                        end,
                    }
                    """)
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauString("host-module")),
          completed(instance.invokeExport("load", List.of())).values());
      assertEquals(List.of(new LuauString("unregistered")), requested);
    }
  }

  @Test
  void aHostLoaderMayReturnATable() {
    InstanceConfig config =
        InstanceConfig.builder()
            .requireLoader(
                (HostFunction)
                    (context, arguments) -> List.of(LuauTable.of("value", new LuauNumber(5))))
            .build();

    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "modules/table",
                    """
                    local load = require :: any
                    return {
                        value = function(): number
                            return load("anything").value
                        end,
                    }
                    """)
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(5)),
          completed(instance.invokeExport("value", List.of())).values());
    }
  }

  @Test
  void theRequireGlobalCanBeLeftOut() {
    InstanceConfig config = InstanceConfig.builder().requireGlobal(false).build();
    try (CompiledChunk chunk =
            LuauRuntime.compile("modules/none", "return type(require)").chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config)) {
      assertEquals(List.of(new LuauString("nil")), completed(instance.execute()).values());
    }
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
