# Sentinel

Sentinel is a local Dependency Impact Analysis Engine for Java and Spring applications. It compares two Git commits and reports source, Spring wiring, configuration and Maven changes with statically inferred affected methods and REST endpoints.

## Prerequisites

- Full JDK 21, including `java` and `javac`, on PATH. Set `JAVA_HOME` to the same JDK for Maven.
- Maven 3.9 or later (`mvn`), Git with worktree support, and Python 3.9 or later.
- Access to Maven repositories or a populated local Maven cache for the analyzed project and Maven plugins.

## Build

From this directory run

```sh
mvn clean package
```

The executable JAR is written to `target/sentinel.jar`. The engine uses the JDK compiler APIs and has no third-party Java runtime dependencies. The CLI requires the JAR to be built first.

## Usage

```sh
python3 sentinel-git /path/to/trusted-repository baseline-ref modified-ref --trust-build
```

Use commit hashes, tags or other Git commit references. JSON is written to stdout and progress or errors to stderr. To save a report, redirect stdout to a file outside the repository.

```sh
python3 sentinel-git /path/to/trusted-repository HEAD~1 HEAD --trust-build --offline > /tmp/impact.json
```

`--offline` uses Maven's local cache. The runner creates detached temporary Git worktrees, resolves dependencies and compiles both revisions without running tests, then removes its worktrees. It leaves the target working tree unchanged, although Git worktree metadata and the Maven cache are used.

**Only analyze trusted repositories.** Maven builds can execute project-controlled plugins and other code. `--trust-build` explicitly acknowledges this. The runner is not a sandbox. Git checkout may also invoke configured filters.

## Supported features

- Java 21 AST extraction and compiler symbol resolution, including overloaded methods, constructors and method references.
- Source declaration, signature, implementation, annotation and REST mapping change detection.
- Spring stereotype and constructor-injection analysis, including supported qualifier and primary selection evidence.
- Version-specific dependency graphs and reverse breadth-first traversal to identify affected methods and REST endpoints.
- Changes to application properties, YAML files, Maven declarations and resolved dependencies.
- JSON output with commit identifiers, change categories, status, methods, endpoints and supporting evidence.

## Limitations

- Target repositories must be single-module Maven projects with Java sources in `src/main/java` and a root `pom.xml`. Both revisions must compile with the available JDK and dependencies. Generated sources and custom source layouts are unsupported.
- Analysis is static. Reflection, runtime configuration, proxies, dynamic registration and complex Spring wiring can produce incomplete or uncertain results. Supported injection evidence is limited to direct constructor assignment to final fields and recognized stereotypes.
- REST routes are inferred from common mapping annotations and literal strings. Complex mapping expressions and composed annotations may be incomplete.
- Property-level impact uses recognized Java `@Value` references. YAML changes are detected at file level. Maven changes generally cannot be mapped to individual methods.
- `RESOLVED` means a static source relationship was found, `POTENTIAL` indicates dispatch or wiring uncertainty, and `UNKNOWN` means no affected source method was identified. None establishes runtime behavior.
- The CLI builds the target project with Maven. Build failures or compiler errors stop analysis to avoid reporting incomplete results.
