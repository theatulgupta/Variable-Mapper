package com.mapper.wala;

import com.ibm.wala.classLoader.IMethod;
import com.ibm.wala.classLoader.JavaLanguage;
import com.ibm.wala.classLoader.Module;
import com.ibm.wala.core.util.config.AnalysisScopeReader;
import com.ibm.wala.ipa.callgraph.AnalysisCacheImpl;
import com.ibm.wala.ipa.callgraph.AnalysisOptions;
import com.ibm.wala.ipa.callgraph.AnalysisScope;
import com.ibm.wala.ipa.callgraph.CGNode;
import com.ibm.wala.ipa.callgraph.CallGraph;
import com.ibm.wala.ipa.callgraph.CallGraphBuilder;
import com.ibm.wala.ipa.callgraph.Entrypoint;
import com.ibm.wala.ipa.callgraph.impl.Util;
import com.ibm.wala.ipa.cha.ClassHierarchy;
import com.ibm.wala.ipa.cha.ClassHierarchyFactory;
import com.ibm.wala.ssa.IR;
import com.ibm.wala.types.ClassLoaderReference;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.MethodKey;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.util.PromptLoader;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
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

// WALA adapter that builds the call graph and turns SSA IR into our common IR format
public class WalaAnalyzer implements FrameworkAnalyzer {

    private static final FrameworkDescriptor DESCRIPTOR =
            new FrameworkDescriptor("wala", "ssa-variable", ".wala");

    @Override
    public FrameworkDescriptor descriptor() {
        return DESCRIPTOR;
    }

    private static final String IR_PROMPT_GUIDE = PromptLoader.load(WalaAnalyzer.class, "/prompts/ir-guide.txt");

    @Override
    public String irPromptGuide() {
        return IR_PROMPT_GUIDE;
    }

    @Override
    public IrIndex analyze(AnalysisRequest request) {
        Map<MethodKey, IrMethod> reachable = new TreeMap<>();
        List<DiagnosticError> errors = new ArrayList<>();

        try {
            AnalysisScope scope = AnalysisScopeReader.instance.makePrimordialScope(null);
            AnalysisScope appScope = AnalysisScopeReader.instance.makeJavaBinaryAnalysisScope(
                    request.classesDir().toAbsolutePath().toString(), null
            );
            List<Module> appModules = appScope.getModules(ClassLoaderReference.Application);
            if (appModules.isEmpty()) {
                errors.add(new DiagnosticError("wala", request.classesDir().toString(), "No compiled classes found in classesDir"));
                return new IrIndex(reachable, errors);
            }
            for (Module mod : appModules) {
                scope.addToScope(ClassLoaderReference.Application, mod);
            }

            for (Path extra : request.extraClasspath()) {
                // put dependency JARs in the extension loader so library code stays out of app mappings
                AnalysisScope extScope = AnalysisScopeReader.instance.makeJavaBinaryAnalysisScope(
                        extra.toAbsolutePath().toString(), null
                );
                for (Module mod : extScope.getModules(ClassLoaderReference.Application)) {
                    scope.addToScope(ClassLoaderReference.Extension, mod);
                }
            }

            Set<String> targetClasses = request.includeLibraries() ? Set.of() : collectTargetClassNames(request.classesDir());
            ClassHierarchy cha = ClassHierarchyFactory.make(scope);
            if (request.allAppMethods()) {
                extractAllAppMethods(cha, targetClasses, reachable, errors);
            } else {
                String mainDescriptor = "L" + request.mainClass().replace('.', '/');
                Iterable<Entrypoint> entrypoints = Util.makeMainEntrypoints(cha, mainDescriptor);

                AnalysisOptions options = new AnalysisOptions(scope, entrypoints);
                CallGraphBuilder<?> builder = buildCallGraphBuilder(request.callGraphAlgorithm(), options, cha);
                CallGraph cg;
                PrintStream originalOut = System.out;
                PrintStream originalErr = System.err;
                PrintStream sink = new PrintStream(OutputStream.nullOutputStream());
                System.setOut(sink);
                System.setErr(sink);
                try {
                    cg = builder.makeCallGraph(options, null);
                } finally {
                    System.setOut(originalOut);
                    System.setErr(originalErr);
                }

                Map<CGNode, Integer> depths = collectReachable(cg, request.includeLibraries(), targetClasses);
                for (Map.Entry<CGNode, Integer> entry : depths.entrySet()) {
                    IMethod method = entry.getKey().getMethod();
                    if (method == null) {
                        continue;
                    }
                    try {
                        if (isSyntheticRoot(method)) {
                            continue;
                        }
                        IR ir = entry.getKey().getIR();
                        if (ir == null) {
                            continue;
                        }
                        MethodKey key = WalaTypeUtils.toMethodKey(method);
                        reachable.put(key, WalaIrExtractor.extract(key, entry.getValue(), method, ir));
                    } catch (Exception ex) {
                        errors.add(new DiagnosticError("wala", method.getSignature(), ex.getMessage()));
                    }
                }
            }
        } catch (Exception ex) {
            errors.add(new DiagnosticError("wala", request.mainClass(), "WALA analysis failed: " + ex.getMessage()));
        }

        return new IrIndex(reachable, errors);
    }

    // walks every concrete method in the app loader when reachability filtering is off
    private void extractAllAppMethods(
            ClassHierarchy cha,
            Set<String> targetClasses,
            Map<MethodKey, IrMethod> output,
            List<DiagnosticError> errors
    ) {
        AnalysisCacheImpl cache = new AnalysisCacheImpl();
        var appLoader = cha.getLoader(ClassLoaderReference.Application);
        appLoader.iterateAllClasses().forEachRemaining(cls -> {
            String className = WalaTypeUtils.toJavaType(cls.getReference());
            if (!targetClasses.isEmpty() && !targetClasses.contains(className)) {
                return;
            }
            for (IMethod method : cls.getDeclaredMethods()) {
                if (method == null) {
                    continue;
                }
                try {
                    if (method.isAbstract() || method.isNative()) {
                        continue;
                    }
                    IR ir = cache.getIR(method);
                    if (ir == null) {
                        continue;
                    }
                    MethodKey key = WalaTypeUtils.toMethodKey(method);
                    output.put(key, WalaIrExtractor.extract(key, 0, method, ir));
                } catch (Exception ex) {
                    errors.add(new DiagnosticError("wala", method.getSignature(), ex.getMessage()));
                }
            }
        });
    }

    // picks either 0-CFA or RTA based on the requested call graph option
    private CallGraphBuilder<?> buildCallGraphBuilder(String algorithm, AnalysisOptions options, ClassHierarchy cha) {
        String algo = algorithm == null ? "cha" : algorithm.toLowerCase();
        AnalysisCacheImpl cache = new AnalysisCacheImpl();
        if ("0cfa".equals(algo) || "spark".equals(algo)) {
            return Util.makeZeroCFABuilder(JavaLanguage.get(), options, cache, cha);
        }
        return Util.makeRTABuilder(options, cache, cha);
    }

    // walks the call graph from entry points and tracks how deep each method is
    private Map<CGNode, Integer> collectReachable(CallGraph cg, boolean includeLibs, Set<String> targetClasses) {
        Map<CGNode, Integer> depths = new LinkedHashMap<>();
        Deque<CGNode> queue = new ArrayDeque<>();

        for (CGNode entry : cg.getEntrypointNodes()) {
            depths.put(entry, 0);
            queue.add(entry);
        }

        while (!queue.isEmpty()) {
            CGNode current = queue.poll();
            int nextDepth = depths.get(current) + 1;
            Iterator<CGNode> succs = cg.getSuccNodes(current);
            while (succs.hasNext()) {
                CGNode succ = succs.next();
                if (!depths.containsKey(succ)) {
                    depths.put(succ, nextDepth);
                    queue.add(succ);
                }
            }
        }

        if (includeLibs) {
            return depths;
        }
        Map<CGNode, Integer> appOnly = new LinkedHashMap<>();
        depths.forEach((node, depth) -> {
            IMethod method = node.getMethod();
            ClassLoaderReference loader = method.getDeclaringClass().getClassLoader().getReference();
            String className = WalaTypeUtils.toJavaType(method.getDeclaringClass().getReference());
            if (ClassLoaderReference.Application.equals(loader)
                    && !isSyntheticRoot(method)
                    && (targetClasses.isEmpty() || targetClasses.contains(className))) {
                appOnly.put(node, depth);
            }
        });
        return appOnly;
    }

    // skips WALA's fake root helper methods since they do not exist in source code
    private boolean isSyntheticRoot(IMethod method) {
        String clsName = method.getDeclaringClass().getName().toString();
        return clsName.contains("FakeRootClass");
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
