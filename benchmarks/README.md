# Benchmarks

All 9 benchmark projects live under `benchmarks/` and are already built and configured in `benchmarks.properties`.

| Project | Build Status | Classes Dir | Configured Entry Point |
|---|---|---|---|
| `sample-app` | Built (`javac --release 17 -g`) | `benchmarks/sample-app/bin` | `com.example.sample.App` |
| `complex-benchmark` | Built (`javac --release 17 -g`) | `benchmarks/complex-benchmark/bin` | `com.example.complex.App` |
| `jsoup` | Built (`mvn compile`) | `benchmarks/jsoup/target/classes` | `org.jsoup.examples.ListLinks` |
| `proton-j` | Built (`mvn compile`) | `benchmarks/proton-j/proton-j/target/classes` | `org.apache.qpid.proton.Proton` (`allAppMethods=true`) |
| `h2` | Built (`mvn compile`) | `benchmarks/h2/h2/target/classes` | `org.h2.tools.Server` |
| `xalan` | Built (`mvn compile`) | `benchmarks/xalan/xalan/target/classes` | `org.apache.xalan.xsltc.cmdline.Compile` |
| `sunflow` | Built | `benchmarks/sunflow/bin` | `org.sunflow.Benchmark` |
| `graphhopper` | Built (`10.2`, `mvn compile`, JDK 17) | `benchmarks/graphhopper/core/target/classes` | `com.graphhopper.util.Downloader` (`allAppMethods=true`) |
| `avrora` | Built (`mvn compile`) | `benchmarks/avrora/avrora/target/classes` | `edu.ucla.cs.compilers.avrora.avrora.Main` (`allAppMethods=true`) |
