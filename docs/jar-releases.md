---
title: JAR Release Selection
---

# JAR Release Selection Guide

What is published, and which file to take. Sizes are measured on the build of this repository.

## GitHub release assets

| File | Size | Contains | Use it for |
|---|---|---|---|
| `condensed-data.jar` | ~1.8 MB | everything: CLI, agent, reader, writer, inflater (JMC classes), the native LZ4 libraries | the default: `java -jar condensed-data.jar ...`, the agent |
| `condensed-data-<version>-reader.jar` | ~0.6 MB | the reader library only, no JMC, CLI or agent | embedding the reader |
| `condensed-data-<version>-jmc.jar` | ~1.2 MB | OSGi bundle for JMC | JMC plugins, see [JMC Integration](jmc-integration.md) |
| `condensed-data-minimal.jar` | ~0.57 MB | CLI and agent without the JMC classes (so no `inflate`), shrunk with ProGuard and re-compressed with ZopFli | a small agent jar for production JVMs; inflate offline with the full jar |

All of them need **JDK 21 or newer**.

## Maven Central

| Artifact | Use it for |
|---|---|
| `me.bechberger:condensed-data` | the universal jar; with the classifier `reader` the reader jar, with `jmc` the JMC bundle (plus `-sources` and `-javadoc`) |
| `me.bechberger:condensed-data-reader` | the reader library as its own artifact with its own pom, see [Reader Library](reader-library.md) |

## Which one?

- Reading `.cjfr` files from Java code: `condensed-data-reader` (or `condensed-data` with the
  `reader` classifier).
- Command line, agent, `inflate` to `.jfr`: `condensed-data.jar`.
- A small agent in a container: `condensed-data-minimal.jar`, and inflate on another machine with
  `condensed-data.jar`.
- JMC: the `jmc` classifier jar.

## Building the variants from source

```shell
mvn package -DskipTests
# universal jar: target/condensed-data.jar, reader and jmc jars: target/condensed-data-<version>-{reader,jmc}.jar

# the femtojar variants (ZopFli, ProGuard) of the universal jar, runs on a JDK 21:
python3 reduce-jar.py femtojar target/condensed-data.jar target/femtojar-jars/
# the minimal jar is target/femtojar-jars/condensed-data-zopfli-proguard.jar

# a platform specific jar (only the native libraries of one platform):
python3 reduce-jar.py reduce target/condensed-data.jar output.jar --platform linux/amd64
```

ProGuard (as used by femtojar) cannot read class files of JDK 25, which is why the library is
compiled with `--release 21` and `reduce-jar.py` runs femtojar on a JDK 21.
