<div align="center">

<img src="docs/logo.svg" width="160" alt="Luau4J">

</div>

# Luau4J

A sandboxed [Luau](https://luau.org/) runtime for the JVM.
Every invocation runs under explicit resource limits.

It targets Java 17 and has no dependencies.
The native Luau library for Windows x86_64, Linux x86_64 and aarch64, and macOS x86_64 and aarch64 sits inside the jar, and nothing is downloaded at run time.

## Get Started

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.leawind:luau4j:<version>")
}
```

A Minecraft mod takes the same version from Modrinth:

```kotlin
repositories {
    maven("https://api.modrinth.com/maven")
}

dependencies {
    modImplementation("maven.modrinth:luau4j:<version>")
}
```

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
    instance.bindExports(0);
    var result = instance.invokeExport("add", List.of(new LuauNumber(2)));
}
```

The root module returns its export table as its first value.
`initialize()` runs its top-level code and hands back the values it returned, and `bindExports(index)` adopts one of them as the export table that `invokeExport(name, arguments)` calls a function from.
`execute()` runs the same chunk with the same return values, so a host that only needs them does not initialize at all.

A script reaches Java only through what the host supplies.
An instance supplies globals, which every module of the script can read:

```java
var api = LuauTable.of("emit", (HostFunction) (context, arguments) -> {
    System.out.println(((LuauString) arguments.get(0)).value());
    return List.of();
});
var config = InstanceConfig.builder().global("api", api).build();
```

`InstanceConfig.builder()` fixes the heap limit, the sandbox, the standard libraries opened and the members added to them, whether a host table is read-only for the script, the `require` global and its loader, and the VM callback hooks.
A host table may carry a metatable that gives it methods and operators.
A `HostContract` declares the types of the globals and host modules for `LuauRuntime.typecheck`, which runs apart from compiling.

## Limits and outcomes

The heap limit is fixed per instance.
One invocation runs under a budget of wall-clock time, safepoint checks, host calls and host output bytes; `ExecutionBudget.DEFAULT` is 250 ms, a million checks, ten thousand calls and 1 MiB.

`ExecutionResult` says what happened: `Completed` with the returned values, `Yielded` when the script suspended itself, `Paused` in the debugger, `RuntimeFailed` with the error value Luau raised, `LimitExceeded` naming the limit and carrying the error value that reached it, or `Terminated`.
A failed call leaves the instance usable: its thread is reset and its globals survive, so a script may fail and run again.
`isFaulted()` reports the rarer case of a broken native boundary, and `reset()` rebuilds the VM from the same bytecode and configuration.
An instance belongs to the thread that created it.

## License

Released under the MIT License; see [`LICENSE`](LICENSE).

## Third-party notices

This project embeds and distributes the [Luau](https://github.com/luau-lang/luau) implementation under the MIT License, which is based on the Lua 5.x implementation, also under the MIT License.
See the [Luau license](https://github.com/luau-lang/luau/blob/master/LICENSE.txt) and the [Lua license](https://github.com/luau-lang/luau/blob/master/lua_LICENSE.txt).
