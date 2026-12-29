# Variable Mapper — Companion Architecture Diagrams

These Mermaid diagrams mirror the architecture diagrams in `docs/system-design-document.docx` and render natively on GitHub and VS Code.

---

## 1. End-to-End Pipeline Architecture

```mermaid
flowchart LR
    subgraph Inputs["Project Inputs"]
        SRC[".java Source Files<br/>(sourceDir)"]
        CLS[".class / JARs<br/>(classesDir, extraClasspath)"]
    end

    subgraph Stage12["Stage 1 & Stage 2: Extraction"]
        PARSER["JavaSourceAnalyzer<br/>(2-Pass JavaParser 3.29)"]
        FWSPI["ServiceLoader&lt;FrameworkAnalyzer&gt;<br/>(soot | wala | taie)"]
        SRCIDX["SourceIndex<br/>Map&lt;MethodKey, SourceMethod&gt;"]
        IRIDX["IrIndex<br/>Map&lt;MethodKey, IrMethod&gt;"]
    end

    subgraph Stage3["Stage 3: Variable Matching"]
        MATCHER["VariableMatcher<br/>6 Ordered Rules (Fixed-Point)<br/>+ SyntheticTempClassifier"]
        LLMSPI["ServiceLoader&lt;LlmModeEngine&gt;<br/>HybridResolver | FullLlmMapper<br/>(1+2 Retry Loop + DiskPromptCache)"]
        SANITY["6-Gate LlmSanityChecker<br/>+ Poison-Rollback Guard<br/>+ matchSingleMethodWithSeeds"]
    end

    subgraph Stage4["Stage 4: Publication"]
        PUB["JsonResultPublisher"]
        OUT["outputs/&lt;project&gt;/&lt;mode&gt;/&lt;framework&gt;/<br/>*-variable-mapping.json<br/>ir/* &amp; diagnostics/*.json"]
    end

    SRC --> PARSER --> SRCIDX --> MATCHER
    CLS --> FWSPI --> IRIDX --> MATCHER
    MATCHER -. "hybrid / llm mode" .-> LLMSPI
    LLMSPI -. "validate &amp; re-seed" .-> SANITY
    SANITY -. "cascade unlock" .-> MATCHER
    MATCHER --> PUB --> OUT
```

---

## 2. Maven Multi-Module DAG & SPI Extension Architecture

```mermaid
flowchart TD
    CLI["cli<br/>(MapperCli, TerminalProgressView)"]
    SRCP["source-parser<br/>(JavaSourceAnalyzer, SourceExprExtractor)"]
    PUBL["publisher<br/>(JsonResultPublisher)"]
    LLMM["llm-mapper<br/>(LlmModeEngineImpl, HybridResolver, FullLlmMapper)"]
    SOOT["soot-adapter<br/>(-Psoot: SootAnalyzer)"]
    WALA["wala-adapter<br/>(-Pwala: WalaAnalyzer)"]
    TAIE["taie-adapter<br/>(-Ptaie: TaieAnalyzer)"]
    CORE["core (Zero Runtime Dependencies)<br/>SPIs: FrameworkAnalyzer, LlmModeEngine, LlmClient, SourceAnalyzer, ResultPublisher"]

    NEWFW["4th IR Framework Plugin<br/>(Implements FrameworkAnalyzer SPI)"]
    NEWLLM["2nd LLM Provider Plugin<br/>(Implements LlmClient SPI)"]

    CLI --> SRCP
    CLI --> PUBL
    CLI -. "runtime SPI" .-> LLMM
    CLI -. "-Psoot" .-> SOOT
    CLI -. "-Pwala" .-> WALA
    CLI -. "-Ptaie" .-> TAIE

    SRCP --> CORE
    PUBL --> CORE
    LLMM --> CORE
    SOOT --> CORE
    WALA --> CORE
    TAIE --> CORE

    NEWFW -. "Zero edits to core/cli" .-> CORE
    NEWLLM -. "Zero edits to core/cli" .-> LLMM
```

---

## 3. Core Data Model Class Diagram

```mermaid
classDiagram
    class MethodKey {
        +String className
        +String returnType
        +String methodName
        +List~String~ paramTypes
        +signature() String
    }

    class LineSpan {
        +int start
        +int end
        +contains(int line) boolean
        +length() int
    }

    class SourceMethod {
        +MethodKey methodKey
        +int startLine
        +int endLine
        +String relativePath
        +List~SourceVariable~ variables
        +List~SourceStmt~ statements
        +List~SourceExpr~ expressions
        +findByNameInScope(String name, int line) List~SourceVariable~
        +statementsAt(int line) List~SourceStmt~
        +expressionsAt(int line) List~SourceExpr~
        +expressionsInRange(int start, int end) List~SourceExpr~
    }

    class SourceVariable {
        +String name
        +String type
        +VariableKind kind
        +int paramIndex
        +LineSpan scope
    }

    class SourceStmt {
        +LineSpan span
        +StatementKind kind
        +String targetVar
    }

    class SourceExpr {
        +LineSpan span
        +String key
        +String text
    }

    class IrMethod {
        +MethodKey methodKey
        +int callDepth
        +List~IrVariable~ variables
        +List~IrStmt~ statements
        +String rawIr
        +boolean syntheticMethod
        +statementsAt(int line) List~IrStmt~
        +defsOf(String targetVar) List~IrStmt~
        +statementsInRange(int start, int end) List~IrStmt~
    }

    class IrVariable {
        +String name
        +String type
        +VariableKind kind
        +int paramIndex
        +String debugName
        +int firstLine
    }

    class IrStmt {
        +int line
        +StatementKind kind
        +String targetVar
        +List~String~ readVars
        +String fieldName
        +IrExpr expr
        +String ownerClass
    }

    class IrExpr {
        +String op
        +List~String~ operands
        +canonicalKey(String op, List~String~ operands) String
    }

    class MappingReport {
        +Map~MethodKey, List~MappingEntry~~ mappedByMethod
        +List~UnresolvedEntry~ unmappedVariables
        +List~UnresolvedEntry~ syntheticVariables
        +List~DiagnosticError~ errors
        +MappingMode mode
        +LlmStats llmStats
        +TimingStats timing
    }

    class MappingEntry {
        +String irVariable
        +String srcVariable
        +int line
    }

    class UnresolvedEntry {
        +String methodSignature
        +String irVariable
        +int line
        +String status
        +String reason
        +List~String~ candidates
        +List~String~ rulesTried
    }

    SourceMethod *-- MethodKey
    SourceMethod *-- SourceVariable
    SourceMethod *-- SourceStmt
    SourceMethod *-- SourceExpr
    SourceVariable *-- LineSpan
    SourceStmt *-- LineSpan
    SourceExpr *-- LineSpan
    IrMethod *-- MethodKey
    IrMethod *-- IrVariable
    IrMethod *-- IrStmt
    IrStmt *-- IrExpr
    MappingReport *-- MappingEntry
    MappingReport *-- UnresolvedEntry
```

---

## 4. Deterministic Fixed-Point Matching Flow

```mermaid
flowchart TD
    START["Sort IrVariables by (firstLine, name)<br/>Initialize pending = all vars, knownMappings = seeds"]
    PASS["Evaluate Primary Rules on each v in pending:<br/>1. ParamAndThisRule<br/>2. DebugNameRule<br/>3. StatementOrderRule<br/>4. ExpressionRule (incl. ownerClass &amp; shape fallback)<br/>6. CopyPropagationRule"]
    PROG{"Did any v match<br/>in Primary Pass?"}
    FALL["Evaluate Fallback Rule (5. FieldAccessRule)<br/>on pending vars NOT marked AMBIGUOUS by Primary Rules"]
    FPROG{"Did FieldAccessRule<br/>match any v?"}
    POST["Post-Loop Classification on remaining pending vars:<br/>Run SyntheticTempClassifier.classifyVariable"]
    DONE["Return sorted MappingEntry list +<br/>UNMAPPED / AMBIGUOUS + SYNTHETIC"]

    START --> PASS --> PROG
    PROG -- "Yes (progressed = true)" --> PASS
    PROG -- "No (primary stalled)" --> FALL --> FPROG
    FPROG -- "Yes (unlocked new operands)" --> PASS
    FPROG -- "No (fixed-point reached)" --> POST --> DONE
```

---

## 5. Hybrid & Full LLM Orchestration Sequence

```mermaid
sequenceDiagram
    autonumber
    participant HR as HybridResolver
    participant VM as VariableMatcher
    participant HP as HybridPrompt / SourceSnippetReader
    participant AC as AzureOpenAiClient + DiskPromptCache
    participant SC as LlmSanityChecker (6 Gates)
    participant MR as MappingReport

    HR->>VM: match(sourceIndex, irIndex, isSyntheticConstantHolder)
    VM-->>HR: Phase 1 Deterministic Report (Locked Mappings + AMBIGUOUS + Root UNMAPPED)

    loop For each MethodWorkItem (up to 1 + 2 Feedback Retries)
        HR->>HP: userPrompt(sourceMethod, irMethod, locked, remainingTargets)
        HP-->>HR: Line-numbered Java snippet + Defining IR stmts + Feedback block
        HR->>AC: completeJson(LlmRequest with strict JSON Schema)
        AC-->>HR: LlmResponse (from SHA-256 disk cache or Azure OpenAI HTTP)
        HR->>SC: Validate each ResolutionItem (6 Soundness Gates + Line Multiplicity)
        SC-->>HR: ValidationResult (Accepted items vs. Rejection reasons + Omitted vars)
    end

    HR->>VM: matchSingleMethodWithSeeds(source, ir, locked + accepted)
    VM-->>HR: SingleMethodResult (Seeded + Deterministically Unlocked Cascades)
    HR->>HR: Poison-Rollback Guard (Verify 100% of Locked Mappings are Unchanged)
    HR->>MR: rebuildReport(mapped, unresolved, synthetic, LlmStats, provenance)
```
