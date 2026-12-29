package com.mapper.soot;

import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.MethodKey;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.util.PromptLoader;
import soot.Body;
import soot.G;
import soot.PackManager;
import soot.Scene;
import soot.SootClass;
import soot.SootMethod;
import soot.jimple.toolkits.callgraph.CallGraph;
import soot.jimple.toolkits.callgraph.Edge;
import soot.options.Options;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

// Soot adapter that builds the call graph and turns Jimple bodies into our common IR format
public class SootAnalyzer implements FrameworkAnalyzer {

    private static final FrameworkDescriptor DESCRIPTOR =
            new FrameworkDescriptor("soot", "jimple-variable", ".jimple");

    @Override
    public FrameworkDescriptor descriptor() {
        return DESCRIPTOR;
    }

    private static final String IR_PROMPT_GUIDE = PromptLoader.load(SootAnalyzer.class, "/prompts/ir-guide.txt");

    @Override
    public String irPromptGuide() {
        return IR_PROMPT_GUIDE;
    }

    @Override
    public boolean isSyntheticConstantHolder(String irVarName) {
        return "$null".equals(irVarName);
    }

    @Override
    public IrIndex analyze(AnalysisRequest request) {
        Map<MethodKey, IrMethod> reachable = new TreeMap<>();
        List<DiagnosticError> errors = new ArrayList<>();

        configureSoot(request);
        try {
            Scene.v().loadNecessaryClasses();
            Set<String> targetClasses = request.includeLibraries() ? Set.of() : collectTargetClassNames(request.classesDir());
            Map<SootMethod, Integer> depths;
            if (request.allAppMethods()) {
                depths = collectAllAppMethods(targetClasses);
            } else {
                SootClass mainClass = Scene.v().getSootClass(request.mainClass());
                mainClass.setApplicationClass();
                Scene.v().setMainClass(mainClass);
                enableCallGraph(request.callGraphAlgorithm());
                PackManager.v().getPack("cg").apply();
                depths = collectReachable(mainClass, request.includeLibraries(), targetClasses);
            }
            for (Map.Entry<SootMethod, Integer> entry : depths.entrySet()) {
                SootMethod method = entry.getKey();
                try {
                    if (!method.isConcrete() || method.isPhantom() || method.getDeclaringClass().isPhantom()) {
                        continue;
                    }
                    Body body = method.retrieveActiveBody();
                    MethodKey key = SootTypeUtils.toMethodKey(method);
                    reachable.put(key, SootIrExtractor.extract(key, entry.getValue(), body, SootTypeUtils.isSyntheticOrBridge(method)));
                } catch (Exception ex) {
                    errors.add(new DiagnosticError("soot", method.getSignature(), ex.getMessage()));
                }
            }
        } catch (Exception ex) {
            errors.add(new DiagnosticError("soot", request.mainClass(), "Soot analysis failed: " + ex.getMessage()));
        }

        return new IrIndex(reachable, errors);
    }

    // sets up classpath, source line numbers, and debug local names for Soot
    private void configureSoot(AnalysisRequest request) {
        G.reset();
        Options opts = Options.v();
        opts.set_prepend_classpath(true);
        opts.set_whole_program(true);
        opts.set_allow_phantom_refs(true);
        opts.set_keep_line_number(true);
        opts.set_output_format(Options.output_format_none);

        opts.set_process_dir(List.of(request.classesDir().toAbsolutePath().toString()));
        StringBuilder cp = new StringBuilder(request.classesDir().toAbsolutePath().toString());
        for (Path extra : request.extraClasspath()) {
            cp.append(File.pathSeparator).append(extra.toAbsolutePath());
        }
        opts.set_soot_classpath(cp.toString());
        if (!request.allAppMethods()) {
            opts.set_main_class(request.mainClass());
        }
        // keep original local variable names when the target project was compiled with debug info
        opts.setPhaseOption("jb", "use-original-names:true");
    }

    // chooses which call graph algorithm Soot should run
    private void enableCallGraph(String algorithm) {
        Options opts = Options.v();
        String algo = algorithm == null ? "cha" : algorithm.toLowerCase();
        switch (algo) {
            case "spark" -> {
                opts.setPhaseOption("cg.cha", "enabled:false");
                opts.setPhaseOption("cg.spark", "enabled:true");
            }
            case "rta" -> {
                opts.setPhaseOption("cg.cha", "enabled:false");
                opts.setPhaseOption("cg.spark", "enabled:true");
                opts.setPhaseOption("cg.spark", "rta:true");
                opts.setPhaseOption("cg.spark", "on-fly-cg:false");
            }
            default -> opts.setPhaseOption("cg.cha", "enabled:true");
        }
    }

    // grabs every concrete app method when the user asks to skip reachability filtering
    private Map<SootMethod, Integer> collectAllAppMethods(Set<String> targetClasses) {
        Map<SootMethod, Integer> all = new LinkedHashMap<>();
        for (SootClass cls : Scene.v().getApplicationClasses()) {
            if (cls.isPhantom()
                    || SootTypeUtils.isJdkOrLibrary(cls.getName())
                    || (!targetClasses.isEmpty() && !targetClasses.contains(cls.getName()))) {
                continue;
            }
            for (SootMethod method : cls.getMethods()) {
                if (!method.isPhantom()) {
                    all.put(method, 0);
                }
            }
        }
        return all;
    }

    // walks the call graph starting from entry points and keeps track of how deep each method is
    private Map<SootMethod, Integer> collectReachable(SootClass mainClass, boolean includeLibs, Set<String> targetClasses) {
        Map<SootMethod, Integer> depths = new LinkedHashMap<>();
        CallGraph cg = Scene.v().getCallGraph();
        Deque<SootMethod> queue = new ArrayDeque<>();

        for (SootMethod entry : Scene.v().getEntryPoints()) {
            depths.putIfAbsent(entry, 0);
            queue.add(entry);
        }
        if (queue.isEmpty() && mainClass.declaresMethodByName("main")) {
            SootMethod main = mainClass.getMethodByName("main");
            depths.put(main, 0);
            queue.add(main);
        }

        while (!queue.isEmpty()) {
            SootMethod current = queue.poll();
            int nextDepth = depths.get(current) + 1;
            Iterator<Edge> edges = cg.edgesOutOf(current);
            while (edges.hasNext()) {
                SootMethod target = edges.next().tgt();
                if (target != null && !depths.containsKey(target)) {
                    depths.put(target, nextDepth);
                    queue.add(target);
                }
            }
        }

        if (includeLibs) {
            return depths;
        }
        Map<SootMethod, Integer> appOnly = new LinkedHashMap<>();
        depths.forEach((method, depth) -> {
            SootClass cls = method.getDeclaringClass();
            if (!method.isPhantom()
                    && !cls.isPhantom()
                    && cls.isApplicationClass()
                    && !SootTypeUtils.isJdkOrLibrary(cls.getName())
                    && (targetClasses.isEmpty() || targetClasses.contains(cls.getName()))) {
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
