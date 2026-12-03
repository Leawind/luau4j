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

A Java project takes the library from Maven Central:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.leawind:luau:<version>")
}
```

A Minecraft mod takes the same library as a mod from Modrinth, so that it is loaded in the development environment and the player does not have to install it by hand:

```kotlin
repositories {
    maven("https://api.modrinth.com/maven")
}

dependencies {
    modImplementation("maven.modrinth:luau:<version>")
}
```

`<version>` is a [release](https://github.com/Leawind/luau/releases) number.
The jar carries the native library for Windows x86_64, Linux x86_64 and aarch64, and macOS x86_64 and aarch64.
musl Linux, Windows ARM64 and Android are not supported.

Players who only want a mod that needs luau drop the file from Modrinth into the `mods` folder.

## Example

```java
var compilation = LuauRuntime.compile("main", """
    local total = 0

    return {
        add = function(value: number): number
            total += value + api.version
            return total
        end,
    }
    """, HostContract.of(Map.of("api", "{ version: number }")));

var config = new InstanceConfig(64L << 20, Map.of("api", new LuauTable(Map.of("version", new LuauNumber(1)))));

try (var chunk = compilation.chunk().orElseThrow();
     var instance = chunk.createInstance(config)) {
    instance.initialize();
    var result = instance.invokeExport("add", List.of(new LuauNumber(2)));
}
```

The configuration carries the heap limit and the globals every VM of the instance starts with.
A global needs its type declared in the `HostContract` the program is compiled with; `InstanceConfig` then supplies the value.
The script reads it by name, and the sandbox freezes the global table that holds it.

The root module must return a table. `initialize()` runs its top-level code once and keeps that table.
`invokeExport(name, arguments)` then calls a function from it.

Scripts reach Java code only through a `HostModule` the host grants.
The host hands a script behaviour as well as data.
A host table carries methods, and its metatable defines arithmetic, comparison, `__tostring`, `__len` and `__call`.
`InstanceConfig` places globals in an instance, so every module in a script reaches the same API without passing it along.
What a script hands back to the host is data.
Every type and member is documented in the javadoc that ships with the release.

A host table may carry a metatable, so a script uses methods and operators on host values:

```java
var metatable = LuauTable.of("__add", (HostFunction) (context, arguments) -> {
    var left = (LuauTable) arguments.get(0);
    var right = (LuauTable) arguments.get(1);
    return List.of(Vec3.add(left, right));
});

var vec = new HostModule("vec3", "1", "return (nil :: any) :: { origin: any }",
    () -> LuauTable.of("origin", Vec3.ofOrigin(metatable)));
```

The script writes `vec.origin + vec.origin`, and `__add` receives both operands.

## Third-party notices

This project embeds and distributes the [Luau](https://github.com/luau-lang/luau) implementation under the MIT License, which is based on the Lua 5.x implementation, also under the MIT License.
See [`native/luau/LICENSE.txt`](native/luau/LICENSE.txt) and [`native/luau/lua_LICENSE.txt`](native/luau/lua_LICENSE.txt).
