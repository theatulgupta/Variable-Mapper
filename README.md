# variable-mapper

This tool reads Java bytecode through **Soot**, **WALA**, or **Tai-e** and maps each framework's IR variables back to the original Java source variable names and expressions using **JavaParser**.

It runs the exact same way on **Windows, macOS, and Linux**.

---

## Requirements
- **JDK 17** (or JDK 25 when analyzing a Java 25 project like `graphhopper`)
- **Maven**

---

## Quick Start

### 1. Build everything once
```bash
mvn install
```

### 2. Run on a project
Pick the framework (`-Psoot`, `-Pwala`, or `-Ptaie`), the project name from `benchmarks.properties`, and optionally `--mode` (`deterministic`, `hybrid`, or `llm`):

```bash
# Deterministic baseline (default, no API calls)
mvn -o -pl cli -Psoot exec:java -Dexec.args="--name complex-benchmark --mode deterministic"

# Hybrid (deterministic + LLM on ambiguous variables, with feedback retries)
mvn -o -pl cli -Pwala exec:java -Dexec.args="--name complex-benchmark --mode hybrid"

# Pure LLM (maps every variable from source + IR, with sanity checks)
mvn -o -pl cli -Ptaie exec:java -Dexec.args="--name complex-benchmark --mode llm"
```

For `hybrid` and `llm` modes, copy `.env.example` to `.env` and fill in your provider credentials (`LLM_PROVIDER`, `AZURE_OPENAI_ENDPOINT`, `AZURE_OPENAI_DEPLOYMENT`, `AZURE_OPENAI_API_KEY`). LLM responses are cached on disk under `cache/llm/` so re-runs reuse identical prompts.

---

## Projects Already Configured

| Name | Description |
|---|---|
| `sample-app` | Small demo app |
| `complex-benchmark` | All-in-one Java test app (Java 21) |
| `jsoup` | HTML parser |
| `sunflow` | Ray tracer |
| `h2` | SQL database engine |
| `proton-j` | AMQP messaging library |
| `xalan` | XSLT processor |
| `avrora` | AVR microcontroller simulator |
| `graphhopper` | Routing engine (`10.2`, JDK 17) |

---

## How to Add and Run a New Benchmark

### Step 1: Put your project in `benchmarks/`
For example: `benchmarks/my-project/`.
Make sure it is compiled (either `target/classes`, `build/classes/java/main`, `out`, or `bin`).

### Step 2: Add it to `benchmarks.properties`
Open [benchmarks.properties](benchmarks.properties) at the root of the repo and add:

```properties
my-project.project=benchmarks/my-project
my-project.main=com.example.Main
```

Optional settings (only add what you need):
```properties
# Extra JARs or class folders, separated by commas
my-project.cp=benchmarks/my-project/lib/dep1.jar,benchmarks/my-project/lib/dep2.jar

# Custom source or compiled classes folder (only if auto-detect doesn't find it)
my-project.src=benchmarks/my-project/source
my-project.classes=benchmarks/my-project/classes

# Analyze every app method instead of only methods reachable from main
my-project.allAppMethods=true

# Call graph mode: cha (default), rta, or spark
my-project.cg=cha
```

Always use forward slashes `/` in paths — Java handles them properly on Windows, macOS, and Linux.

### Step 3: Run it
```bash
mvn -o -pl cli -Psoot exec:java -Dexec.args="--name my-project"
mvn -o -pl cli -Pwala exec:java -Dexec.args="--name my-project"
mvn -o -pl cli -Ptaie exec:java -Dexec.args="--name my-project"
```

---

## Where to Find the Results

Every mode saves symmetrically under `outputs/<project>/<mode>/<framework>/` (`deterministic`, `hybrid`, or `llm`):

```text
outputs/jsoup/soot/
├── soot-variable-mapping.json       # Verified mappings only (no identity or synthetic vars)
├── ir/                              # Raw IR files dumped for each method
└── diagnostics/
    ├── summary.json                 # Totals: methods, published, skipped, unmapped, ambiguous
    ├── unmapped-variables.json      # Unmapped and ambiguous variables with reasons
    ├── synthetic-variables.json     # Compiler-generated helper variables filtered out
    ├── synthetic-methods.json       # Compiler-generated methods filtered out
    ├── missing-source.json          # Methods where source code was not found
    └── errors.json                  # Written only if something failed
```

---

## Project Structure
- `core` — data models, plugin interfaces, sanity checker, and deterministic matching rules
- `source-parser` — extracts variables, scopes, statements, and expressions from Java source
- `llm-mapper` — `hybrid` and `llm` mode engines, prompts, schemas, disk cache, and Azure OpenAI client
- `soot-adapter` — Soot plugin (`jimple-variable`, `.jimple`)
- `wala-adapter` — WALA plugin (`ssa-variable`, `.wala`)
- `taie-adapter` — Tai-e plugin (`taie-variable`, `.taie`)
- `publisher` — writes mapping JSONs, raw IR dumps, and diagnostics
- `cli` — reads `benchmarks.properties` and runs the selected plugin and mode

---

## Adding a New Analysis Framework
1. Create a new Maven module that depends on `core`.
2. Implement `com.mapper.core.spi.FrameworkAnalyzer`.
3. Register its class name in `src/main/resources/META-INF/services/com.mapper.core.spi.FrameworkAnalyzer`.
4. Add a Maven profile in `cli/pom.xml` that puts the new module on the runtime classpath.

No changes are needed in `core`, `source-parser`, `publisher`, or `cli`.
