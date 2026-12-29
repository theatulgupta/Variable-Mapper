# Generalized Variable Mapper

Maps native IR variables from **Soot (Jimple)**, **WALA (SSA)**, and **Tai-e** back to their original Java source variable names and expressions using **JavaParser**.

Works identically on **Windows, macOS, and Linux**.

---

## Requirements

- **JDK 17+** (project compiles targeting Java 17; use **JDK 21+** when analyzing Java 21 bytecode such as `complex-benchmark`)
- **Maven 3.x**

Verify your setup:

```bash
java -version
mvn -version
```

---

## Quick Start

### 1. Build Once

```bash
mvn clean install
```

### 2. Run on a Project

Choose a framework profile (`-Psoot`, `-Pwala`, or `-Ptaie`), a project key from `benchmarks.properties`, and a mode (`deterministic`, `hybrid`, or `llm`):

```bash
# Deterministic (default, rules only, no API calls)
mvn -o -pl cli -Psoot exec:java "-Dexec.args=--name complex-benchmark --mode deterministic"

# Hybrid (deterministic rules + LLM for ambiguous/unmapped variables with feedback retries)
mvn -o -pl cli -Pwala exec:java "-Dexec.args=--name complex-benchmark --mode hybrid"

# Full LLM (maps all variables from source + IR, gated by 6 sanity checks)
mvn -o -pl cli -Ptaie exec:java "-Dexec.args=--name complex-benchmark --mode llm"

# Dry run (validates .env and counts target methods without calling the API)
mvn -o -pl cli -Psoot exec:java "-Dexec.args=--name complex-benchmark --mode hybrid --dry-run"
```

> **Note:** Quoting `"-Dexec.args=..."` works across Windows PowerShell, CMD, macOS, and Linux.

### 3. LLM Configuration (Required Only for `hybrid` and `llm` Modes)

Copy `.env.example` to `.env` in the repository root and set the three required values:

```env
AZURE_OPENAI_ENDPOINT=https://your-resource-name.openai.azure.com
AZURE_OPENAI_DEPLOYMENT=gpt-6-luna
AZURE_OPENAI_API_KEY=your-azure-openai-api-key
```

Responses are cached by SHA-256 hash under `cache/llm/` so repeated runs reuse identical prompts at zero cost. Token pricing is read from `llm-pricing.properties`.

---

## CLI Options

| Flag                    | Default           | Description                                                                |
| ----------------------- | ----------------- | -------------------------------------------------------------------------- |
| `-n`, `--name`      | _(required)_    | Project key defined in `benchmarks.properties`                           |
| `-m`, `--mode`      | `deterministic` | Execution mode: `deterministic`, `hybrid`, or `llm`                  |
| `-f`, `--framework` | `all`           | Framework plugin id (`soot`, `wala`, `taie`) or `all` on classpath |
| `-o`, `--output`    | `outputs`       | Root output directory                                                      |
| `--dry-run`           | `false`         | Validate `.env` and estimate targets without making API calls            |
| `--compact`           | `false`         | Show only stage progress and the final summary table                       |
| `--show-methods`      | `false`         | Print per-method status rows for all methods                               |

---

## Pre-Configured Projects

| Name                  | Description                          |
| --------------------- | ------------------------------------ |
| `sample-app`        | Small demo application               |
| `complex-benchmark` | All-in-one Java test suite (Java 21) |
| `jsoup`             | HTML parser                          |
| `sunflow`           | Ray tracer                           |
| `h2`                | SQL database engine                  |
| `proton-j`          | AMQP messaging library               |
| `xalan`             | XSLT processor                       |
| `avrora`            | AVR microcontroller simulator        |
| `graphhopper`       | Routing engine (`10.2`, JDK 17)    |

---

## Adding a New Benchmark

1. **Place the compiled project** under `benchmarks/my-project/` (compiled classes in `target/classes`, `build/classes/java/main`, `out`, or `bin`).
2. **Register it in `benchmarks.properties`** (always use forward slashes `/`):

```properties
my-project.project=benchmarks/my-project
my-project.main=com.example.Main

# Optional overrides:
# my-project.cp=benchmarks/my-project/lib/dep1.jar,benchmarks/my-project/lib/dep2.jar
# my-project.src=benchmarks/my-project/source
# my-project.classes=benchmarks/my-project/classes
# my-project.allAppMethods=true
# my-project.cg=cha          # cha (default), rta, or spark

```

3. **Run it:**

```bash
mvn -o -pl cli -Psoot exec:java "-Dexec.args=--name my-project"
mvn -o -pl cli -Pwala exec:java "-Dexec.args=--name my-project"
mvn -o -pl cli -Ptaie exec:java "-Dexec.args=--name my-project"

```

---

## Output Layout

Every run writes to `outputs/<project>/<mode>/<framework>/`:

```text
outputs/<project>/<mode>/<framework>/
├── <framework>-variable-mapping.json   # Verified mappings (skips identity & synthetic vars)
├── ir/                                 # Raw IR dump per reachable method (.jimple / .wala / .taie)
└── diagnostics/
    ├── summary.json                    # Method/variable counts, timings, and LLM token/cost totals
    ├── unmapped-variables.json         # Unmapped and ambiguous variables with reasons and candidates
    ├── synthetic-variables.json        # Compiler-generated helper variables filtered out
    ├── synthetic-methods.json          # Compiler-generated methods filtered out
    ├── missing-source.json             # Reachable methods without matching source code
    ├── llm-stats.json                  # Per-method LLM usage & costs (hybrid / llm modes)
    ├── llm-rejected.json               # Suggestions rejected by LlmSanityChecker (hybrid / llm modes)
    ├── mapping-provenance.json         # Origin of each mapping (hybrid / llm modes)
    └── errors.json                     # Written only if a non-fatal error occurred

```

---

## Module Overview

| Module            | Responsibility                                                                                                      |
| ----------------- | ------------------------------------------------------------------------------------------------------------------- |
| `core`          | Shared models, SPI interfaces, fixed-point matcher (6 rules), `SyntheticTempClassifier`, and `LlmSanityChecker` |
| `source-parser` | Two-pass JavaParser analyzer extracting variables, scopes, constants, statements, and expression keys               |
| `soot-adapter`  | Soot 4.6.0 plugin (`jimple-variable`, `.jimple`)                                                                |
| `wala-adapter`  | WALA 1.9.0 plugin (`ssa-variable`, `.wala`)                                                                     |
| `taie-adapter`  | Tai-e 0.5.4 plugin (`taie-variable`, `.taie`)                                                                   |
| `llm-mapper`    | `HybridResolver`, `FullLlmMapper`, `AzureOpenAiClient`, SHA-256 `DiskPromptCache`, and cost estimator       |
| `publisher`     | Writes mapping JSONs, raw IR dumps, and diagnostic reports                                                          |
| `cli`           | Picocli runner, `benchmarks.properties` loader, terminal UI, and Maven profiles                                   |

---

## Adding a New Analysis Framework

1. Create a Maven module depending on `core`.
2. Implement `com.mapper.core.spi.FrameworkAnalyzer`.
3. Register the implementation in `src/main/resources/META-INF/services/com.mapper.core.spi.FrameworkAnalyzer`.
4. Add a Maven profile in `cli/pom.xml` to include the module at runtime.

No changes are required in `core`, `source-parser`, `publisher`, or `cli`.
