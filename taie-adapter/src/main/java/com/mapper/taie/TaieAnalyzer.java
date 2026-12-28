package com.mapper.taie;

import com.mapper.core.model.IrIndex;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.MethodKey;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.util.PromptLoader;
import pascal.taie.Main;
import pascal.taie.World;
import pascal.taie.analysis.graph.callgraph.CallGraph;
import pascal.taie.analysis.graph.callgraph.CallGraphBuilder;
import pascal.taie.ir.IR;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.language.classes.JMethod;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

// Tai-e adapter that runs Tai-e and turns its IR into our common format
public class TaieAnalyzer implements FrameworkAnalyzer {

    private static final FrameworkDescriptor DESCRIPTOR =
            new FrameworkDescriptor("taie", "taie-variable", ".taie");

    @Override
    public FrameworkDescriptor descriptor() {
        return DESCRIPTOR;
    }

    private static final String IR_PROMPT_GUIDE = PromptLoader.load(TaieAnalyzer.class, "/prompts/ir-guide.txt");

    @Override
    public String irPromptGuide() {
        return IR_PROMPT_GUIDE;
    }

    @Override
    public boolean isSyntheticConstantHolder(String irVarName) {
        return TaieTypeUtils.isSyntheticConstant(irVarName);
    }

    @Override
    public IrIndex analyze(AnalysisRequest request) {
        Map<MethodKey, IrMethod> reachable = new TreeMap<>();
        List<DiagnosticError> errors = new ArrayList<>();

        PrintStream originalOut = System.out;
        Path tempOutputDir = null;
        try {
            // keep Tai-e's internal logs out of the workspace root
            tempOutputDir = Files.createTempDirectory("taie-work-");
            List<String> args = buildTaieArgs(request);
            args.add("--output-dir");
            args.add(tempOutputDir.toAbsolutePath().toString());
            // reset global World state so repeated runs in one JVM stay isolated
            World.reset();
            // silence Tai-e's stdout banner ("Writing log to...", "Scanning...") to keep terminal UI clean
            System.setOut(new PrintStream(OutputStream.nullOutputStream()));
            try {
                Main.main(args.toArray(String[]::new));
            } finally {
                System.setOut(originalOut);
            }

            Set<String> targetClasses = request.includeLibraries() ? Set.of() : collectTargetClassNames(request.classesDir());
            Map<JMethod, Integer> depths;
            if (request.allAppMethods()) {
                depths = collectAllAppMethods(targetClasses);
            } else {
                CallGraph<Invoke, JMethod> cg = World.get().getResult(CallGraphBuilder.ID);
                if (cg == null) {
                    errors.add(new DiagnosticError("taie", request.mainClass(), "Tai-e call graph was not produced"));
                    return new IrIndex(reachable, errors);
                }
                depths = collectReachable(cg, request.includeLibraries(), targetClasses);
            }
            for (Map.Entry<JMethod, Integer> entry : depths.entrySet()) {
                JMethod method = entry.getKey();
                try {
                    if (method.isAbstract() || method.isNative() || method.getDeclaringClass().isPhantom()) {
                        continue;
                    }
                    IR ir = method.getIR();
                    MethodKey key = TaieTypeUtils.toMethodKey(method);
                    reachable.put(key, TaieIrExtractor.extract(key, entry.getValue(), ir, TaieTypeUtils.isSyntheticOrBridge(method)));
                } catch (Exception ex) {
                    errors.add(new DiagnosticError("taie", method.getSignature(), ex.getMessage()));
                }
            }
        } catch (Exception ex) {
            errors.add(new DiagnosticError("taie", request.mainClass(), "Tai-e analysis failed: " + ex.getMessage()));
        } finally {
            deleteQuietly(tempOutputDir);
        }

        return new IrIndex(reachable, errors);
    }

    // removes Tai-e's temporary log directory without failing the analysis run
    private void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    // turns our request settings into command-line flags that Tai-e expects
    private List<String> buildTaieArgs(AnalysisRequest request) {
        List<String> args = new ArrayList<>();
        // put target project classes in -acp (app) and extra dependency paths in -cp (library)
        args.add("-acp");
        args.add(request.classesDir().toAbsolutePath().toString());
        for (Path extra : request.extraClasspath()) {
            args.add("-cp");
            args.add(extra.toAbsolutePath().toString());
        }
        if (request.allAppMethods()) {
            // Tai-e 0.5.4 requires at least one analysis id; 'cfg' builds IR without needing a main() method
            args.add("-a");
            args.add("cfg");
        } else {
            args.add("-m");
            args.add(request.mainClass());
            args.add("-a");
            args.add("cg=algorithm:" + mapAlgorithm(request.callGraphAlgorithm()));
        }
        args.add("-scope");
        args.add(request.includeLibraries() ? "REACHABLE" : "APP");
        return args;
    }

    // maps our call graph option names to the ones Tai-e understands
    private String mapAlgorithm(String algo) {
        if (algo == null) {
            return "cha";
        }
        return switch (algo.toLowerCase()) {
            case "rta" -> "rta";
            case "spark", "pta", "ci" -> "ci";
            default -> "cha";
        };
    }

    // grabs every declared app method when reachability filtering is off
    private Map<JMethod, Integer> collectAllAppMethods(Set<String> targetClasses) {
        Map<JMethod, Integer> all = new LinkedHashMap<>();
        World.get().getClassHierarchy().applicationClasses()
                .filter(cls -> !cls.isPhantom() && (targetClasses.isEmpty() || targetClasses.contains(cls.getName())))
                .forEach(cls -> cls.getDeclaredMethods().forEach(method -> all.put(method, 0)));
        return all;
    }

    // walks the call graph from entry methods and tracks how deep each method is
    private Map<JMethod, Integer> collectReachable(
            CallGraph<Invoke, JMethod> cg,
            boolean includeLibs,
            Set<String> targetClasses
    ) {
        Map<JMethod, Integer> depths = new LinkedHashMap<>();
        Deque<JMethod> queue = new ArrayDeque<>();

        cg.entryMethods().forEach(entry -> {
            depths.putIfAbsent(entry, 0);
            queue.add(entry);
        });

        while (!queue.isEmpty()) {
            JMethod current = queue.poll();
            int nextDepth = depths.get(current) + 1;
            cg.callSitesIn(current).forEach(callSite ->
                    cg.getCalleesOf(callSite).forEach(callee -> {
                        if (callee != null && !depths.containsKey(callee)) {
                            depths.put(callee, nextDepth);
                            queue.add(callee);
                        }
                    }));
        }

        if (includeLibs) {
            return depths;
        }
        Map<JMethod, Integer> appOnly = new LinkedHashMap<>();
        depths.forEach((method, depth) -> {
            String clsName = method.getDeclaringClass().getName();
            if (!method.getDeclaringClass().isPhantom()
                    && method.getDeclaringClass().isApplication()
                    && (targetClasses.isEmpty() || targetClasses.contains(clsName))) {
                appOnly.put(method, depth);
            }
        });
        return appOnly;
    }

    // lists every class name compiled inside the target project's classes folder
    private Set<String> collectTargetClassNames(Path classesDir) {
        Set<String> names = new HashSet<>();
        if (classesDir == null || !Files.isDirectory(classesDir)) {
            return names;
        }
        try (Stream<Path> walk = Files.walk(classesDir)) {
            walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class")).forEach(p -> {
                String rel = classesDir.relativize(p).toString();
                String noExt = rel.substring(0, rel.length() - ".class".length());
                names.add(noExt.replace('/', '.').replace('\\', '.'));
            });
        } catch (IOException ignored) {
            return Set.of();
        }
        return names;
    }
}
