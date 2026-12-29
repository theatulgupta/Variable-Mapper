package com.mapper.cli;

import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.pipeline.MappingPipeline;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.publisher.JsonResultPublisher;
import com.mapper.source.JavaSourceAnalyzer;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.concurrent.Callable;

// entry point: loads project settings from benchmarks.properties and runs selected framework plugins
@Command(name = "variable-mapper", mixinStandardHelpOptions = true,
        description = "Maps native IR variables from pluggable analysis frameworks back to Java source variables.")
public class MapperCli implements Callable<Integer> {

    private static final String CONFIG_NAME = "benchmarks.properties";

    @Option(names = {"-n", "--name"}, required = true,
            description = "Project name from benchmarks.properties.")
    private String projectName;

    @Option(names = {"-f", "--framework"}, defaultValue = "all",
            description = "Framework plugin id (soot, wala, taie) or 'all' (default: all on classpath).")
    private String framework;

    @Option(names = {"-o", "--output"}, defaultValue = "outputs",
            description = "Root output directory (default: outputs).")
    private Path outputDir;

    @Option(names = {"-m", "--mode"}, defaultValue = "deterministic",
            description = "Mapping mode: deterministic (default), hybrid, or llm.")
    private String modeName;

    @Option(names = {"--dry-run"},
            description = "Validate .env and estimate LLM calls without invoking the API.")
    private boolean dryRun;

    @Option(names = {"--show-methods"},
            description = "Print a status row for every method even on large benchmarks.")
    private boolean showMethods;

    @Option(names = {"--compact"},
            description = "Show only stages, global progress bar, and final summary table.")
    private boolean compact;

    public static void main(String[] args) {
        int exitCode = new CommandLine(new MapperCli()).execute(args);
        System.exit(exitCode);
    }

    @Override
    public Integer call() {
        AnalysisRequest request = loadRequest(projectName);
        if (request == null) {
            return 1;
        }

        Map<String, FrameworkAnalyzer> plugins = loadPlugins();
        if (plugins.isEmpty()) {
            System.err.println("No FrameworkAnalyzer SPI plugins found on classpath.");
            return 1;
        }

        List<FrameworkAnalyzer> selected = selectPlugins(plugins);
        if (selected.isEmpty()) {
            System.err.println("Unknown framework '" + framework + "'. Available plugins: " + plugins.keySet());
            return 1;
        }

        MappingMode mode;
        try {
            mode = MappingMode.fromString(modeName);
        } catch (IllegalArgumentException ex) {
            System.err.println(ex.getMessage());
            return 1;
        }

        MappingPipeline pipeline = new MappingPipeline(
                new JavaSourceAnalyzer(),
                new VariableMatcher(),
                new JsonResultPublisher()
        );

        TerminalProgressView view = new TerminalProgressView(showMethods, compact);
        List<String> frameworkIds = selected.stream().map(p -> p.descriptor().id()).toList();
        view.printStartupCard(projectName, request, frameworkIds, mode, dryRun);

        List<TerminalProgressView.RunSummary> summaries = new ArrayList<>();
        for (int i = 0; i < selected.size(); i++) {
            FrameworkAnalyzer plugin = selected.get(i);
            String id = plugin.descriptor().id();
            view.printFrameworkHeader(id, i + 1, selected.size());
            long start = System.nanoTime();
            MappingReport report = pipeline.run(request, plugin, mode, dryRun, view);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            summaries.add(new TerminalProgressView.RunSummary(id, report, elapsedMs));
        }
        Path reportOutDir = outputDir.resolve(projectName).resolve(mode.id());
        view.printSummaryTable(summaries, reportOutDir);

        return 0;
    }

    // reads project path, main class, optional classpath, and flags from benchmarks.properties
    private AnalysisRequest loadRequest(String name) {
        Path file = resolveConfigFile();
        if (file == null) {
            System.err.println("Config file not found: " + CONFIG_NAME);
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        } catch (IOException ex) {
            System.err.println("Failed to read " + file + ": " + ex.getMessage());
            return null;
        }

        String prefix = name + ".";
        String proj = props.getProperty(prefix + "project");
        String main = props.getProperty(prefix + "main");
        if (proj == null || main == null) {
            System.err.println("Project '" + name + "' not found in " + file);
            return null;
        }

        Path base = file.toAbsolutePath().normalize().getParent();
        Path projectDir = base.resolve(proj.trim());
        Path sourceDir = optionalPath(base, props.getProperty(prefix + "src"), detectSourceDir(projectDir));
        Path classesDir = optionalPath(base, props.getProperty(prefix + "classes"), detectClassesDir(projectDir));

        List<Path> extraClasspath = new ArrayList<>();
        String cp = props.getProperty(prefix + "cp");
        if (cp != null && !cp.isBlank()) {
            for (String entry : cp.split(",")) {
                if (!entry.isBlank()) {
                    extraClasspath.add(base.resolve(entry.trim()));
                }
            }
        }

        String cg = props.getProperty(prefix + "cg", "cha").trim();
        boolean includeLibs = Boolean.parseBoolean(props.getProperty(prefix + "includeLibs"));
        boolean allApp = Boolean.parseBoolean(props.getProperty(prefix + "allAppMethods"));

        return new AnalysisRequest(projectDir, sourceDir, classesDir, extraClasspath, main.trim(), outputDir, cg, includeLibs, allApp, name);
    }

    private Path optionalPath(Path base, String value, Path fallback) {
        return (value != null && !value.isBlank()) ? base.resolve(value.trim()) : fallback;
    }

    // checks both the current directory and parent repo root (for mvn -pl cli exec:java)
    private Path resolveConfigFile() {
        Path direct = Path.of(CONFIG_NAME);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(CONFIG_NAME).normalize();
        return Files.isRegularFile(parent) ? parent : null;
    }

    // discovers all FrameworkAnalyzer SPI plugins present on the runtime classpath
    private Map<String, FrameworkAnalyzer> loadPlugins() {
        Map<String, FrameworkAnalyzer> map = new TreeMap<>();
        for (FrameworkAnalyzer plugin : ServiceLoader.load(FrameworkAnalyzer.class)) {
            map.put(plugin.descriptor().id().toLowerCase(), plugin);
        }
        return map;
    }

    // picks either every discovered plugin ('all') or the single requested plugin id
    private List<FrameworkAnalyzer> selectPlugins(Map<String, FrameworkAnalyzer> plugins) {
        if ("all".equalsIgnoreCase(framework)) {
            return plugins.values().stream()
                    .sorted(Comparator.comparing(p -> p.descriptor().id()))
                    .toList();
        }
        FrameworkAnalyzer found = plugins.get(framework.toLowerCase());
        return found == null ? List.of() : List.of(found);
    }

    private Path detectSourceDir(Path root) {
        List<Path> candidates = List.of(root.resolve("src/main/java"), root.resolve("src"));
        return candidates.stream().filter(Files::isDirectory).findFirst().orElse(root);
    }

    private Path detectClassesDir(Path root) {
        List<Path> candidates = List.of(
                root.resolve("target/classes"),
                root.resolve("build/classes/java/main"),
                root.resolve("out"),
                root.resolve("bin")
        );
        return candidates.stream().filter(Files::isDirectory).findFirst().orElse(root);
    }
}
