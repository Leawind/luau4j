# Benchmarks

JMH benchmarks for the JVM side of the runtime: loading the native library, compiling a module,
starting a VM, invoking an export and crossing into a host function.
Each benchmark class documents what it measures and which measurement to subtract from which.

Run the whole suite:

```bash
./gradlew :benchmarks:jmh
```

Pass JMH options after `--jmhArgs`, for example one benchmark and shorter iterations:

```bash
./gradlew :benchmarks:jmh --jmhArgs "InvocationBenchmark -wi 0 -i 1 -w 1 -r 1"
```

`./gradlew :benchmarks:jmhJar` writes a self-contained jar, so a run does not need Gradle:

```bash
java -jar benchmarks/build/libs/benchmarks-jmh.jar
```

The benchmarks load the native library from the local build of `:core`, so they describe this
machine's CPU, JVM and compiler settings. Compare numbers from the same machine only.
