package com.mapper.core.matching;

import com.mapper.core.matching.rules.CopyPropagationRule;
import com.mapper.core.matching.rules.DebugNameRule;
import com.mapper.core.matching.rules.ExpressionRule;
import com.mapper.core.matching.rules.FieldAccessRule;
import com.mapper.core.matching.rules.ParamAndThisRule;
import com.mapper.core.matching.rules.StatementOrderRule;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.UnresolvedEntry;
import com.mapper.core.pipeline.ProgressListener;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

// matches IR variables to source variables using rules in priority order
public class VariableMatcher {

    private final List<MappingRule> rules;

    public VariableMatcher() {
        this(List.of(
                new ParamAndThisRule(),
                new DebugNameRule(),
                new StatementOrderRule(),
                new ExpressionRule(),
                new FieldAccessRule(),
                new CopyPropagationRule()
        ));
    }

    public VariableMatcher(List<MappingRule> rules) {
        this.rules = List.copyOf(rules);
    }

    // runs our matching rules on every reachable method and puts failures into diagnostics
    public MappingReport match(SourceIndex sourceMap, IrIndex analysisOutput) {
        return match(sourceMap, analysisOutput, ProgressListener.NOOP);
    }

    // runs our matching rules on every reachable method while reporting per-method and per-variable progress
    public MappingReport match(SourceIndex sourceMap, IrIndex analysisOutput, ProgressListener listener) {
        return match(sourceMap, analysisOutput, listener, name -> false);
    }

    // runs our matching rules with a framework-supplied predicate for synthetic constant-holder names
    public MappingReport match(
            SourceIndex sourceMap,
            IrIndex analysisOutput,
            ProgressListener listener,
            Predicate<String> frameworkConstantHolder
    ) {
        ProgressListener cb = listener == null ? ProgressListener.NOOP : listener;
        Predicate<String> constHolder = frameworkConstantHolder == null ? name -> false : frameworkConstantHolder;
        Map<MethodKey, List<MappingEntry>> mappedByMethod = new LinkedHashMap<>();
        List<UnresolvedEntry> unmapped = new ArrayList<>();
        List<UnresolvedEntry> syntheticVars = new ArrayList<>();
        List<String> missingSource = new ArrayList<>();
        List<String> syntheticMethods = new ArrayList<>();
        List<DiagnosticError> allErrors = new ArrayList<>();
        allErrors.addAll(sourceMap.errors());
        allErrors.addAll(analysisOutput.errors());

        int mappedCount = 0;
        int unmappedCount = 0;
        int syntheticVarCount = 0;
        int ambiguousCount = 0;
        int totalMethods = analysisOutput.reachableMethods().size();
        int methodIndex = 0;
        cb.onMatchingStart(totalMethods);

        // match each reachable method in reachability order
        for (Map.Entry<MethodKey, IrMethod> entry : analysisOutput.reachableMethods().entrySet()) {
            methodIndex++;
            MethodKey methodKey = entry.getKey();
            IrMethod ir = entry.getValue();
            Optional<SourceMethod> maybeSource = sourceMap.find(methodKey);

            if (maybeSource.isEmpty()) {
                if (ir.syntheticMethod() || SyntheticTempClassifier.isSyntheticMethod(methodKey)) {
                    syntheticMethods.add(methodKey.signature());
                } else {
                    missingSource.add(methodKey.signature());
                }
                cb.onMethodDone(methodIndex, totalMethods, methodKey, 0, 0, 0, 0, 0);
                continue;
            }

            cb.onMethodStart(methodIndex, totalMethods, methodKey, ir.variables().size());
            MethodOutcome outcome = matchMethod(maybeSource.get(), ir, cb, constHolder);
            if (!outcome.entries().isEmpty()) {
                mappedByMethod.put(methodKey, outcome.entries());
            }
            unmapped.addAll(outcome.unmapped());
            syntheticVars.addAll(outcome.synthetic());
            mappedCount += outcome.entries().size();
            syntheticVarCount += outcome.synthetic().size();
            int methodPub = 0;
            int methodId = 0;
            for (MappingEntry me : outcome.entries()) {
                if (me.irVariable().equals(me.srcVariable())) {
                    methodId++;
                } else {
                    methodPub++;
                }
            }
            int methodUnm = 0;
            int methodAmb = 0;
            for (UnresolvedEntry failed : outcome.unmapped()) {
                if ("AMBIGUOUS".equals(failed.status())) {
                    ambiguousCount++;
                    methodAmb++;
                } else {
                    unmappedCount++;
                    methodUnm++;
                }
            }
            cb.onMethodDone(methodIndex, totalMethods, methodKey,
                    methodPub, methodId, outcome.synthetic().size(), methodUnm, methodAmb);
        }

        missingSource.sort(String::compareTo);
        syntheticMethods.sort(String::compareTo);
        Comparator<UnresolvedEntry> byLocation = Comparator.comparing(UnresolvedEntry::methodSignature)
                .thenComparingInt(UnresolvedEntry::line)
                .thenComparing(UnresolvedEntry::irVariable);
        unmapped.sort(byLocation);
        syntheticVars.sort(byLocation);

        return new MappingReport(
                mappedByMethod,
                unmapped,
                syntheticVars,
                missingSource,
                syntheticMethods,
                allErrors,
                analysisOutput.reachableMethods().size(),
                mappedCount,
                unmappedCount,
                syntheticVarCount,
                ambiguousCount
        );
    }

    // keeps running passes over a method until no more variables can be resolved
    private MethodOutcome matchMethod(
            SourceMethod source,
            IrMethod ir,
            ProgressListener listener,
            Predicate<String> frameworkConstantHolder
    ) {
        List<IrVariable> sortedVars = ir.variables().stream()
                .sorted(Comparator.comparingInt(IrVariable::firstLine)
                        .thenComparing(IrVariable::name))
                .toList();

        Map<String, String> knownMappings = new TreeMap<>();
        Map<String, MappingEntry> matchedEntries = new TreeMap<>();
        List<IrVariable> pending = new ArrayList<>(sortedVars);

        // keep repeating passes so exact rules (params, debug names, statements, expressions, copies)
        // finish before FieldAccessRule falls back to bare field names
        List<MappingRule> primaryRules = rules.stream().filter(r -> !(r instanceof FieldAccessRule)).toList();
        List<MappingRule> fallbackRules = rules.stream().filter(FieldAccessRule.class::isInstance).toList();

        boolean progressed = true;
        while (progressed && !pending.isEmpty()) {
            progressed = false;
            List<IrVariable> stillPending = new ArrayList<>();
            for (IrVariable irVar : pending) {
                int line = resolveLine(source, irVar);
                Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, false);
                if (attempt.matchedSource() != null) {
                    knownMappings.put(irVar.name(), attempt.matchedSource());
                    matchedEntries.put(irVar.name(), new MappingEntry(irVar.name(), attempt.matchedSource(), line));
                    listener.onVariableResolved(ir.methodKey(), irVar.name(), attempt.matchedSource(), line,
                            irVar.name().equals(attempt.matchedSource()) ? "ID" : "MATCHED");
                    progressed = true;
                } else {
                    stillPending.add(irVar);
                }
            }
            pending = stillPending;
            // once primary rules stall, run FieldAccessRule and loop back if it unlocks new expressions
            // never let FieldAccessRule overwrite an explicit AMBIGUOUS verdict from a primary rule (e.g. this.tier vs super.tier)
            if (!progressed && !pending.isEmpty() && !fallbackRules.isEmpty()) {
                List<IrVariable> afterFallback = new ArrayList<>();
                for (IrVariable irVar : pending) {
                    int line = resolveLine(source, irVar);
                    Attempt primaryCheck = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, false);
                    if ("AMBIGUOUS".equals(primaryCheck.status())) {
                        afterFallback.add(irVar);
                        continue;
                    }
                    Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, fallbackRules, false);
                    if (attempt.matchedSource() != null) {
                        knownMappings.put(irVar.name(), attempt.matchedSource());
                        matchedEntries.put(irVar.name(), new MappingEntry(irVar.name(), attempt.matchedSource(), line));
                        listener.onVariableResolved(ir.methodKey(), irVar.name(), attempt.matchedSource(), line,
                                irVar.name().equals(attempt.matchedSource()) ? "ID" : "MATCHED");
                        progressed = true;
                    } else {
                        afterFallback.add(irVar);
                    }
                }
                pending = afterFallback;
            }
        }

        // separate leftover compiler temps from genuinely unmapped or ambiguous variables
        List<UnresolvedEntry> failed = new ArrayList<>();
        List<UnresolvedEntry> synthetic = new ArrayList<>();
        for (IrVariable irVar : pending) {
            int line = resolveLine(source, irVar);
            // evaluate primaryRules first so FieldAccessRule cannot mask an explicit AMBIGUOUS verdict as MATCHED
            Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, true);
            if (!"AMBIGUOUS".equals(attempt.status()) && !fallbackRules.isEmpty()) {
                attempt = evaluateRules(source, ir, irVar, line, knownMappings, rules, true);
            }
            Optional<String> syntheticReason = SyntheticTempClassifier.classifyVariable(
                    source, ir, irVar, line, frameworkConstantHolder
            );
            if (!"AMBIGUOUS".equals(attempt.status()) && syntheticReason.isPresent()) {
                listener.onVariableResolved(ir.methodKey(), irVar.name(), syntheticReason.get(), line, "SYN");
                synthetic.add(new UnresolvedEntry(
                        ir.methodKey().signature(),
                        irVar.name(),
                        line,
                        "SYNTHETIC",
                        syntheticReason.get(),
                        List.of(),
                        attempt.rulesTried()
                ));
            } else {
                listener.onVariableResolved(ir.methodKey(), irVar.name(), attempt.reason(), line, attempt.status());
                failed.add(new UnresolvedEntry(
                        ir.methodKey().signature(),
                        irVar.name(),
                        line,
                        attempt.status(),
                        attempt.reason(),
                        attempt.candidates(),
                        attempt.rulesTried()
                ));
            }
        }

        return new MethodOutcome(matchedEntries.values().stream().sorted().toList(), failed, synthetic);
    }

    // tries each rule in order for one variable and leaves ties as ambiguous instead of guessing
    private Attempt evaluateRules(
            SourceMethod source,
            IrMethod ir,
            IrVariable irVar,
            int line,
            Map<String, String> knownMappings,
            List<MappingRule> activeRules,
            boolean recordRulesTried
    ) {
        MatchContext context = new MatchContext(source, ir, irVar, line, knownMappings);
        List<String> rulesTried = recordRulesTried ? new ArrayList<>(activeRules.size()) : List.of();
        String ambiguousReason = null;
        List<String> ambiguousCandidates = List.of();
        String lastReason = "no matching rule";

        for (MappingRule rule : activeRules) {
            if (recordRulesTried) {
                rulesTried.add(rule.name());
            }
            RuleResult result = rule.tryMatch(context);
            if (result.status() == RuleResult.Status.MATCHED) {
                return new Attempt(result.sourceVariable(), "MATCHED", result.reason(), result.candidates(), rulesTried);
            }
            if (result.status() == RuleResult.Status.AMBIGUOUS && ambiguousReason == null) {
                ambiguousReason = result.reason();
                ambiguousCandidates = result.candidates();
            } else if (!isGenericNoMatch(result.reason())) {
                lastReason = result.reason();
            }
        }

        if (ambiguousReason != null) {
            return new Attempt(null, "AMBIGUOUS", ambiguousReason, ambiguousCandidates, rulesTried);
        }
        return new Attempt(null, "UNMAPPED", lastReason, List.of(), rulesTried);
    }

    private static boolean isGenericNoMatch(String reason) {
        return reason.startsWith("no copy, cast, or phi definition")
                || reason.startsWith("no field access tied to variable")
                || reason.startsWith("accessed field not declared in method source evidence");
    }

    // falls back to the method start line when bytecode lacks line number tags
    private int resolveLine(SourceMethod source, IrVariable irVar) {
        int line = irVar.firstLine();
        if (line > 0) {
            return line;
        }
        return source.startLine();
    }

    public record SingleMethodResult(
            List<MappingEntry> entries,
            List<UnresolvedEntry> unmapped,
            List<UnresolvedEntry> synthetic
    ) {
    }

    // runs the deterministic fixed-point matcher on one method with pre-seeded LLM tie-breakers
    public SingleMethodResult matchSingleMethodWithSeeds(
            SourceMethod source,
            IrMethod ir,
            Map<String, String> seededMappings
    ) {
        return matchSingleMethodWithSeeds(source, ir, seededMappings, name -> false);
    }

    // runs the deterministic fixed-point matcher on one method with framework-specific constant filtering
    public SingleMethodResult matchSingleMethodWithSeeds(
            SourceMethod source,
            IrMethod ir,
            Map<String, String> seededMappings,
            Predicate<String> frameworkConstantHolder
    ) {
        Predicate<String> constHolder = frameworkConstantHolder == null ? name -> false : frameworkConstantHolder;
        List<IrVariable> sortedVars = ir.variables().stream()
                .sorted(Comparator.comparingInt(IrVariable::firstLine)
                        .thenComparing(IrVariable::name))
                .toList();

        Map<String, String> knownMappings = new TreeMap<>(seededMappings);
        Map<String, MappingEntry> matchedEntries = new TreeMap<>();
        List<IrVariable> pending = new ArrayList<>();

        for (IrVariable irVar : sortedVars) {
            String seeded = seededMappings.get(irVar.name());
            if (seeded != null) {
                int line = resolveLine(source, irVar);
                matchedEntries.put(irVar.name(), new MappingEntry(irVar.name(), seeded, line));
            } else {
                pending.add(irVar);
            }
        }

        List<MappingRule> primaryRules = rules.stream().filter(r -> !(r instanceof FieldAccessRule)).toList();
        List<MappingRule> fallbackRules = rules.stream().filter(FieldAccessRule.class::isInstance).toList();

        boolean progressed = true;
        while (progressed && !pending.isEmpty()) {
            progressed = false;
            List<IrVariable> stillPending = new ArrayList<>();
            for (IrVariable irVar : pending) {
                int line = resolveLine(source, irVar);
                Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, false);
                if (attempt.matchedSource() != null) {
                    knownMappings.put(irVar.name(), attempt.matchedSource());
                    matchedEntries.put(irVar.name(), new MappingEntry(irVar.name(), attempt.matchedSource(), line));
                    progressed = true;
                } else {
                    stillPending.add(irVar);
                }
            }
            pending = stillPending;
            if (!progressed && !pending.isEmpty() && !fallbackRules.isEmpty()) {
                List<IrVariable> afterFallback = new ArrayList<>();
                for (IrVariable irVar : pending) {
                    int line = resolveLine(source, irVar);
                    Attempt primaryCheck = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, false);
                    if ("AMBIGUOUS".equals(primaryCheck.status())) {
                        afterFallback.add(irVar);
                        continue;
                    }
                    Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, fallbackRules, false);
                    if (attempt.matchedSource() != null) {
                        knownMappings.put(irVar.name(), attempt.matchedSource());
                        matchedEntries.put(irVar.name(), new MappingEntry(irVar.name(), attempt.matchedSource(), line));
                        progressed = true;
                    } else {
                        afterFallback.add(irVar);
                    }
                }
                pending = afterFallback;
            }
        }

        List<UnresolvedEntry> failed = new ArrayList<>();
        List<UnresolvedEntry> synthetic = new ArrayList<>();
        for (IrVariable irVar : pending) {
            int line = resolveLine(source, irVar);
            Attempt attempt = evaluateRules(source, ir, irVar, line, knownMappings, primaryRules, true);
            if (!"AMBIGUOUS".equals(attempt.status()) && !fallbackRules.isEmpty()) {
                attempt = evaluateRules(source, ir, irVar, line, knownMappings, rules, true);
            }
            Optional<String> syntheticReason = SyntheticTempClassifier.classifyVariable(source, ir, irVar, line, constHolder);
            if (!"AMBIGUOUS".equals(attempt.status()) && syntheticReason.isPresent()) {
                synthetic.add(new UnresolvedEntry(
                        ir.methodKey().signature(), irVar.name(), line,
                        "SYNTHETIC", syntheticReason.get(), List.of(), attempt.rulesTried()
                ));
            } else {
                failed.add(new UnresolvedEntry(
                        ir.methodKey().signature(), irVar.name(), line,
                        attempt.status(), attempt.reason(), attempt.candidates(), attempt.rulesTried()
                ));
            }
        }

        return new SingleMethodResult(matchedEntries.values().stream().sorted().toList(), failed, synthetic);
    }

    private record Attempt(
            String matchedSource,
            String status,
            String reason,
            List<String> candidates,
            List<String> rulesTried
    ) {
    }

    private record MethodOutcome(
            List<MappingEntry> entries,
            List<UnresolvedEntry> unmapped,
            List<UnresolvedEntry> synthetic
    ) {
    }
}
