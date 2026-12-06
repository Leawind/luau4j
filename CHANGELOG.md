# Changelog

The notable changes of each release, written for the projects that use this one.
The versions follow semantic versioning, and the sections follow the categories of Keep a Changelog.

## [0.3.0] - 2026-12-04

### Breaking changes

- The project is published under the name `luau4j`: the Maven coordinates are `io.github.leawind:luau4j`, the mod ID is `luau4j`, the display name is `Luau4J`, the Java package is `io.github.leawind.luau4j`, and a release JAR is named `luau4j-<version>.jar`. The earlier releases stay available at their coordinates and package.
- A function is a value that crosses the boundary: a script hands a closure to a host function as `LuauFunction`, the host calls it during the invocation or after it returns, and a host function may return a function of its own.
  `ScriptInstance.call` invokes any callable value, including a table that carries `__call`, and `invokeExport` is the shortcut for a named member of the export table.
- A Luau string is a byte string: `LuauString` carries the strings whose bytes are text, and `LuauByteString` carries every other string, so a script that returns `string.char(0xff)` or uses such bytes as a key hands the host the bytes instead of failing the call.
- `LuauArray` is gone: a table holds the keys a Luau table holds, so a script table arrives as `LuauTable` with those keys and a sequence is built with `LuauTable.sequence`.
  `LuauTable.values()` is keyed by the Luau key, nil is not a table entry, and a table that is sparse or mixes key types arrives as it is.
- A script table that carries a metatable, and one that refers to itself, arrive as `LuauTableRef`, which names the table itself: the host reads and writes its entries in place, and a host function that keeps the tables it receives declares it with `HostFunction.keepingTableReferences`.
- A host module exports one table rather than a flat set of functions.
  A host that supplies an export table returns the table itself.
- `ExecutionResult.RuntimeFailed` carries the error value Luau raised, as `ErrorValue`, beside the message.
  A non-string error keeps the value itself when it is data and its Luau type name otherwise, so it no longer reads `Unknown Luau error`.
- A shared execution allowance is tracked by the caller: `ExecutionScope` is gone, and `ExecutionBudget.remainingAfter` with `ExecutionMetrics.plus` compute the remainder of an allowance across calls.
- Compilation is separate from the type check: `LuauRuntime.compile` turns sources into bytecode, `LuauRuntime.typecheck` checks them against a `HostContract` and its `TypeCheckOptions`, and an instance accepts every global its `InstanceConfig` supplies.
- A failed call leaves the instance usable: a script error, a rejected value, a reached limit and a debugger termination arrive as a result, the failed thread is reset, the globals survive, and `isFaulted` reports only a broken native boundary.
- `initialize` runs the root chunk and adopts its first returned value when it is a table, `execute` may run the root chunk at any time, and `bindExports` adopts a returned table explicitly.
- `InstanceConfig` accepts any positive heap limit up to the 1 GiB ceiling: the previous 16 MiB minimum is gone.
- `InstanceConfig` also fixes the sandbox, the standard libraries opened and the members added to them, whether a host table is read-only, the `require` global and its loader, and the VM callback hooks; a configuration other than the shorthands is assembled with `InstanceConfig.builder()`.

### Added

- The VM callback hooks of Luau reach the host: safepoints, thread creation and destruction, the debugger events, coroutine resume, allocation and release, atoms and finalizers.
  A hook that asks for an interrupt ends the current call, which reports a failure.
  A hook names every thread it concerns, a finalizer reports both threads, a protected error reaches the hook with the value Luau raised, and the atom hook receives the string's bytes.
- The compiler accepts every option Luau defines, including the type and constant callbacks of a library member.
- A program can drive the collector through every garbage-collection operation Luau offers, and an instance opens only the standard libraries it asks for.
- A script may suspend itself with `coroutine.yield`: the call returns the yielded values, and resuming continues with the values handed back.
  A suspended call keeps its host context and its remaining budget, and the time it stays suspended is not charged to it.
- A suspended yield can be resumed with an error value: the yield expression raises it, so a protecting `pcall` catches it and an unprotected yield fails the invocation.
- A script instance can be given globals, which every module reads by name.
  A global may be a host table, so scripts call the host functions it holds and use the methods and operators its metatable defines.
  The sandbox freezes the table that holds the globals, every VM receives its own copy, and resetting the instance restores the values.
- Tables a host provides may be nested, may carry data beside their functions, and may have a metatable.
  Scripts call their members and use methods and operators such as addition, length, equality and conversion to text on them.
- A method a host metatable defines receives the table the script called it on, and a host value that appears twice in one call is one table for the script, so `rawequal` answers for it.
- Three-dimensional vectors cross the Java/Luau boundary as `LuauVector`, and scripts can use Luau's native vector arithmetic and equality on them.
- A host function may report a failure as a Luau value, so a script catches a structured failure such as a table through `pcall` rather than a message about it.
  A failure whose value has no representation at the boundary reports its message instead.
- A paused program can be inspected through its debugger: the coroutines it created, the call frames of each coroutine, locals and arguments with read and write access, closure upvalues, a formatted stack trace, a breakpoint placed on a closure, raw single-step mode and a hook that runs on a suspended coroutine.
  A handle read from one pause stops working when execution continues.
- A loaded module reports the line coverage of its functions, one entry per function, indexed by the absolute line number of the module, with `-1` for a line that carries no coverage instruction, when the program was compiled with coverage enabled.
- A host break hook can ask whether execution stands on a breakpoint instruction.
- A live instance exchanges globals with its script: the host reads a global as the value the script holds and writes one the script reads.
- A script buffer arrives as `LuauBufferRef`, which names the buffer itself, so the host reads and writes its bytes in place.
- Coverage is read per module or per function, so a closure the host holds reports the lines it ran.

### Changed

- A table a host provides is read-only for the script by default, and an instance may allow scripts to write it.
  A script hands that table back to a host function as the data it holds.

### Fixed

- A pause reports the depth of the paused stack and includes frames written in native code, whose line is `-1`.

## [0.2.0] - 2026-11-28

### Breaking changes

- The Java package is `io.github.leawind.luau` now.
  Code that imported the previous package has to be updated.
- `LuauRuntime` is a utility class.
  The `getInstance()` accessor is gone, and its methods are called statically.
- The library is published to Maven Central as `io.github.leawind:luau`, with the native library of every supported platform inside the jar.
  The Minecraft mod is published as before.

### Changed

- Every type and member of the public API is documented, and the Javadoc is attached to the release.
- Compilation diagnostics carry the exact source range they refer to.
- Android is recognised as its own platform instead of being taken for Linux.
- The loader metadata names the project and describes it as a library for other mods.

## [0.1.1] - 2026-11-27

### Changed

- The Linux native libraries are built against glibc 2.28, so they run on older distributions than before.
- The native library is rebuilt when a compile definition changes, so the reported versions always match the jar.
- The mod declares its dependencies the way every mod loader reads them.
- The MSVC runtime is linked statically into the Windows library.

## [0.1.0] - 2026-07-27

### Added

- First release.

[0.3.0]: https://github.com/Leawind/luau4j/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/Leawind/luau4j/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/Leawind/luau4j/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/Leawind/luau4j/releases/tag/v0.1.0
