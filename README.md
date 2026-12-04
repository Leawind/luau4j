<div align="center">

<img src="docs/logo.svg" width="160" alt="luau">

</div>

# Luau

A sandboxed [Luau](https://luau.org/) runtime for the JVM.
Every invocation runs under explicit resource limits.

It targets Java 17 and has no dependencies.
The native Luau library for every supported platform sits inside the jar, and nothing is downloaded at run time.
It is also published as a Minecraft mod, for mods that would rather not bundle it.

## Get Started

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.leawind:luau:<version>")
}
```

For a Minecraft mod, take the same version from Modrinth instead:

```kotlin
repositories {
    maven("https://api.modrinth.com/maven")
}

dependencies {
    modImplementation("maven.modrinth:luau:<version>")
}
```

The jar carries the native library for Windows x86_64, Linux x86_64 and aarch64, and macOS x86_64 and aarch64.

## Example

```java
var compilation = LuauRuntime.compile("main", """
    local total = 0

    return {
        add = function(value: number): number
            total += value
            return total
        end,
    }
    """);

try (var chunk = compilation.chunk().orElseThrow();
     var instance = chunk.createInstance()) {
    instance.initialize();
    var result = instance.invokeExport("add", List.of(new LuauNumber(2)));
}
```

The root module returns its export table as its first value.
`initialize()` runs its top-level code and adopts that table, and `invokeExport(name, arguments)` calls a function from it.
The table is not frozen, so a module keeps writing to it.
`execute()` runs the root chunk without adopting anything, and `bindExports(index)` adopts a returned table explicitly.

A script reaches Java only through what the host supplies: data and behaviour.
A host table carries methods, and its metatable defines the operators a script applies to it.
The configuration of an instance supplies globals, which every module of the script can read:

```java
var api = LuauTable.of("emit", (HostFunction) (context, arguments) -> {
    System.out.println(((LuauString) arguments.get(0)).value());
    return List.of();
});
var config = new InstanceConfig(64L << 20, Map.of("api", api));
```

A host contract declares the types of those globals for `LuauRuntime.typecheck`, which is a separate step from compiling, and a host module exports host tables to `require`.
A global that names a standard library closes that library for the instance.

## Limits and outcomes

The heap limit is fixed per instance.
One invocation runs under a budget of wall-clock time, safepoint checks, host calls and host output bytes; `ExecutionBudget.DEFAULT` is 250 ms, a million checks, ten thousand calls and 1 MiB.

`ExecutionResult` says what happened: `Completed` with the returned values, `Yielded` when the script suspended itself, `Paused` in the debugger, `RuntimeFailed` with the error value Luau raised, `LimitExceeded` naming the limit, or `Terminated`.
A failed call leaves the instance usable: its thread is reset and its globals survive, so a script may fail and run again.
`isFaulted()` reports the rarer case of a broken native boundary, and `reset()` rebuilds the VM from the same bytecode and configuration.
An instance belongs to the thread that created it.

## Luau interfaces

The interfaces Luau offers its embedder are passed through rather than reshaped: the callback hooks the VM raises, every compiler option, every garbage-collection operation and the standard libraries an instance opens, script yields and their resumption, the error value of a failure, and a debugger that lists coroutines and frames, reads locals, arguments and upvalues, and reports line coverage.

Every type and member is documented in the javadoc that ships with the release.

## License

Released under the MIT License; see [`LICENSE`](LICENSE).

## Third-party notices

This project embeds and distributes the [Luau](https://github.com/luau-lang/luau) implementation under the MIT License, which is based on the Lua 5.x implementation, also under the MIT License.
See the [Luau license](https://github.com/luau-lang/luau/blob/master/LICENSE.txt) and the [Lua license](https://github.com/luau-lang/luau/blob/master/lua_LICENSE.txt).
