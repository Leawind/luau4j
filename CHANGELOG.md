# Changelog

## Unreleased

Breaking changes:

- A host module exports one table rather than a flat set of functions.
  A host that supplies an export table returns the table itself.
- `ExecutionResult.RuntimeFailed` carries the error value Luau raised, as `ErrorValue`, beside the message.
  A non-string error keeps the value itself when it is data and its Luau type name otherwise, so it no longer reads `Unknown Luau error`.

Changes:

- Tables a host provides may be nested, may carry data beside their functions, and may have a metatable.
  Scripts call their members and use methods and operators such as addition, length, equality and conversion to text on them.
- A table a host provides is read-only for the script, and the script cannot hand one back as data.
- Three-dimensional vectors cross the Java/Luau boundary as `LuauVector`, and scripts can use Luau's native vector arithmetic and equality on them.
- A script instance can be given globals: the program declares their types when it is compiled, each instance supplies the values, and scripts read them by name.
  The sandbox freezes the table that holds them, every VM receives its own copy, and resetting the instance restores the values.
- A global can be a host table, so scripts call the host functions it holds and use the methods and operators its metatable defines, while the table itself stays read-only.
- A host function may report a failure as a Luau value, so a script catches a structured failure such as a table through `pcall` rather than a message about it.
  A failure whose value has no representation at the boundary reports its message instead.
- A paused program can be inspected through its debugger: the coroutines it created, the call frames of each coroutine, locals and arguments with read and write access, closure upvalues, a formatted stack trace, a breakpoint placed on a closure, raw single-step mode and a hook that runs on a suspended coroutine.
  A handle read from one pause stops working when execution continues.

## 0.2.0

Breaking changes:

- The Java package is `io.github.leawind.luau` now.
  Code that imported the previous package has to be updated.
- `LuauRuntime` is a utility class.
  The `getInstance()` accessor is gone, and its methods are called statically.
- The library is published to Maven Central as `io.github.leawind:luau`, with the native library of every supported platform inside the jar.
  The Minecraft mod is published as before.

Changes:

- Every type and member of the public API is documented, and the Javadoc is attached to the release.
- Compilation diagnostics carry the exact source range they refer to.
- Android is recognised as its own platform instead of being taken for Linux.
- The loader metadata names the project and describes it as a library for other mods.

## 0.1.1

- The Linux native libraries are built against glibc 2.28, so they run on older distributions than before.
- The native library is rebuilt when a compile definition changes, so the reported versions always match the jar.
- The mod declares its dependencies the way every mod loader reads them.
- The MSVC runtime is linked statically into the Windows library.
