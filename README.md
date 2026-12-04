<div align="center">

<img src="docs/logo.svg" width="160" alt="luau">

</div>

# Luau

A sandboxed [Luau](https://luau.org/) runtime for the JVM.
Every invocation runs under explicit resource limits.

It targets Java 17 and has no dependencies.
Native Luau libraries for every supported platform are bundled inside the jar.
Nothing is downloaded at run time.
It is also published as a Minecraft mod, for mods that would rather not bundle it.

## Get Started

### Use in a java project

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.leawind:luau:<version>")
}
```

### Use in a Minecraft mod

```kotlin
repositories {
    maven("https://api.modrinth.com/maven")
}

dependencies {
    modImplementation("maven.modrinth:luau:<version>")
}
```

The jar carries the native library for:

- Windows x86_64
- Linux x86_64 / aarch64
- macOS x86_64 / aarch64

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

The root module must return a table.
`initialize()` runs its top-level code once and keeps that table.
`invokeExport(name, arguments)` then calls a function from it.

### Host values

A script reaches Java only through what the host supplies: data and behaviour.
A host table carries methods, and its metatable defines the operators a script applies to it.
A host function can be a member of any table the host hands over, and a table anywhere in a host value keeps its metatable.
Instance globals put the same values in reach of every module of a script.
What a script hands back to the host is data.

A host module exports host tables, and one metatable serves any number of them:

```java
private static double number(LuauTable table, String key) {
    return ((LuauNumber) table.values().get(key)).value();
}

private static LuauNumber sum(LuauTable left, LuauTable right, String key) {
    return new LuauNumber(number(left, key) + number(right, key));
}

var metatable = LuauTable.of("__add", (HostFunction) (context, arguments) -> {
    var left = (LuauTable) arguments.get(0);
    var right = (LuauTable) arguments.get(1);
    return List.of(LuauTable.of(
        "x", sum(left, right, "x"),
        "y", sum(left, right, "y"),
        "z", sum(left, right, "z")));
});
var origin = LuauTable.builder().field("x", new LuauNumber(0)).field("y", new LuauNumber(0))
    .field("z", new LuauNumber(0)).metatable(metatable).build();
var offset = LuauTable.builder().field("x", new LuauNumber(1)).field("y", new LuauNumber(2))
    .field("z", new LuauNumber(3)).metatable(metatable).build();

var vec = new HostModule("vec3", "1", """
    type Vec3Table = { x: number, y: number, z: number }
    type Vec3Meta = { __add: (Vec3, Vec3) -> Vec3 }
    export type Vec3 = typeof(setmetatable({} :: Vec3Table, {} :: Vec3Meta))
    return (nil :: any) :: { origin: Vec3, offset: Vec3 }
    """, () -> LuauTable.of("origin", origin, "offset", offset));
```

The script reaches the module with `require("vec3")`.
It writes `vec.origin + vec.offset`, and `__add` receives both operands.
The type of the export states the operators as well: `typeof(setmetatable(...))` is how a Luau type says that a table carries a metatable, so the type checker accepts the operator and a misspelt one is still an error.

### Globals

The contract the program is compiled with declares the type of each global.
The configuration of an instance fixes the heap limit and supplies the value of each global.
A global is a host value or a host function, so a script can call `emit(...)` directly instead of reaching through a table.

```java
var source = "return { x = function(): number return origin.x end }";
var contract = HostContract.of(Map.of("origin", "Vec3"), vec);
var config = new InstanceConfig(64L << 20, Map.of("origin", origin));
var chunk = LuauRuntime.compile("main", Map.of("main", source), contract).chunk().orElseThrow();
var instance = chunk.createInstance(config);
```

A global may also take the name of a standard library, which closes that library for the instance.
The contract declares the name with type `nil`, and the configuration supplies `LuauNil`; a script that reaches for the library then fails to compile instead of failing at run time.

### Limits and outcomes

The heap limit is fixed per instance; one invocation additionally runs under a budget of wall-clock time, safepoint checks, host calls and host output bytes.
`ExecutionBudget.DEFAULT` is 250 ms, a million safepoint checks, ten thousand host calls and 1 MiB of host output.

```java
var budget = new ExecutionBudget(Duration.ofMillis(250), 1_000_000, 10_000, 1 << 20);
var result = instance.invokeExport("add", List.of(new LuauNumber(2)), HostCallContext.empty(), budget);
```

`ExecutionResult` says what happened: `Completed` with the returned values, `Yielded` when the script suspended itself, `Paused` in the debugger, `RuntimeFailed` with the error value Luau raised, `LimitExceeded` naming the limit that was reached, or `Terminated`.
A failure, a reached limit or a termination leaves the instance faulted, and it refuses further calls until `reset()` builds a clean VM from the same bytecode and configuration.
Every result carries the usage of the invocation.

An instance belongs to the thread that created it and rejects calls from any other thread.

### Capabilities

Luau offers its embedder more than execution, and those interfaces are passed through rather than reshaped:

- the callback hooks the VM raises, from safepoints to thread lifetime, allocation and finalizers
- every compiler option, including the type and constant callbacks of a library member
- every garbage-collection operation, and the choice of standard libraries an instance opens
- script yields, resumed with values or with an error
- the error value of a failure, across the boundary in both directions
- a debugger that lists the coroutines and frames of a paused program, reads locals, arguments and upvalues, and reports line coverage

Every type and member is documented in the javadoc that ships with the release.

## License

The library is released under the MIT License; see [`LICENSE`](LICENSE).

## Third-party notices

This project embeds and distributes the [Luau](https://github.com/luau-lang/luau) implementation under the MIT License, which is based on the Lua 5.x implementation, also under the MIT License.
See the [Luau license](https://github.com/luau-lang/luau/blob/master/LICENSE.txt) and the [Lua license](https://github.com/luau-lang/luau/blob/master/lua_LICENSE.txt).
