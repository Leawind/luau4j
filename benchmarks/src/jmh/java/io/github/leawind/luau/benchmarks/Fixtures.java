package io.github.leawind.luau.benchmarks;

import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauTable;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.util.List;

/**
 * Script text, host modules and arguments the benchmarks share, so they measure the same program.
 */
final class Fixtures {
  /** A module with the shapes the API is used for: arithmetic exports, a loop and table results. */
  static final String SOURCE =
      """
      local total = 0
      local function add(a: number, b: number): number
          total += a + b
          return total
      end
      local function eight(a: number, b: number, c: number, d: number, e: number, f: number, g: number, h: number): number
          return a + b + c + d + e + f + g + h
      end
      local function spin(n: number): number
          local s = 0
          for i = 1, n do
              s += i
          end
          return s
      end
      return {
          add = add,
          eight = eight,
          spin = spin,
          array = function(n: number): {number}
              local t: {number} = {}
              for i = 1, n do
                  t[i] = i
              end
              return t
          end,
          buildOnly = function(n: number): number
              local t: {number} = {}
              for i = 1, n do
                  t[i] = i
              end
              return #t
          end,
      }
      """;

  /** The same loop, with one call into Java on every iteration. */
  static final String HOST_SOURCE =
      """
      local host = require("bench/host@1")
      return {
          loop = function(n: number): number
              local s = 0
              for i = 1, n do
                  s += host.noop()
              end
              return s
          end,
      }
      """;

  static final String HOST_MODULE_NAME = "bench/host@1";

  static final List<LuauValue> TWO_ARGUMENTS = numbers(1, 2);
  static final List<LuauValue> EIGHT_ARGUMENTS = numbers(1, 2, 3, 4, 5, 6, 7, 8);
  static final List<LuauValue> HUNDRED = numbers(100);
  static final List<LuauValue> THOUSAND = numbers(1000);

  static HostModule hostModule() {
    return new HostModule(
        HOST_MODULE_NAME,
        "1",
        "return (nil :: any) :: { noop: () -> number }",
        () ->
            LuauTable.of(
                "noop", (HostFunction) (context, arguments) -> List.of(new LuauNumber(0))));
  }

  static List<LuauValue> numbers(double... values) {
    LuauValue[] converted = new LuauValue[values.length];
    for (int index = 0; index < values.length; index++) {
      converted[index] = new LuauNumber(values[index]);
    }
    return List.of(converted);
  }

  private Fixtures() {}
}
