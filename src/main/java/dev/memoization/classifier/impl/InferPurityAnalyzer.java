package dev.memoization.classifier.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.MethodInfo;
import dev.memoization.classifier.PurityAnalyzer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * An implementation of PurityAnalyzer that uses Facebook's Infer tool.
 */
public class InferPurityAnalyzer implements PurityAnalyzer {

    private static final Logger logger = LoggerFactory.getLogger(InferPurityAnalyzer.class);
    private static final int INFER_TIMEOUT_MINUTES = 10;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final Set<String> ALLOWED_SKIPPED_METHODS = Set.of(); // empty for now. Store stdlib methods that are pure.

    @Override
    public Set<String> getImpureMethods(String projectPath) throws MemoizationAnalysisException {
        logger.info("Running Infer --impurity analysis...");
        return runInfer(projectPath, "--impurity-only", "IMPURE_FUNCTION");
    }

    @Override
    public Set<String> getPureMethods(String projectPath) throws MemoizationAnalysisException {
        logger.info("Running Infer --purity analysis...");
        return runInfer(projectPath, "--purity-only", "PURE_FUNCTION");
    }

    /**
     * A generic method to run an Infer analysis.
     * @param projectPath The path to the source code.
     * @param analysisFlag The Infer command-line flag (e.g., "--impurity-only" or "--purity-only").
     * @param bugType The "bug_type" string to look for in the JSON report.
     * @return A set of Soot signatures for methods matching the analysis type.
     */
    private Set<String> runInfer(String projectPath, String analysisFlag, String bugType) throws MemoizationAnalysisException {
        logger.info("Starting Infer analysis with flag: {}", analysisFlag);
        Path tempDir = null;
        try {
            checkInferAvailability();
            tempDir = Files.createTempDirectory("infer-analysis-");
            String outputDir = tempDir.toAbsolutePath().toString();

            List<String> command = new ArrayList<>(List.of("infer", "run", analysisFlag, "--results-dir", outputDir, "--"));

            // Check for Maven project, otherwise fall back to javac
            File pomFile = new File(projectPath, "pom.xml");
            if (pomFile.exists()) {
                logger.info("Found pom.xml, using Maven for build.");
                command.add("mvn");
                command.add("clean");
                command.add("package");
            } else {
                logger.info("No pom.xml found, falling back to javac.");
                try (Stream<Path> walk = Files.walk(Paths.get(projectPath))) {
                    List<String> javaFiles = walk.map(Path::toString).filter(f -> f.endsWith(".java")).collect(Collectors.toList());
                    if (javaFiles.isEmpty()) {
                        logger.warn("No .java files found in {}. Skipping Infer analysis.", projectPath);
                        return new HashSet<>();
                    }
                    command.add("javac");
                    command.addAll(javaFiles);
                }
            }

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(new File(projectPath));
            pb.redirectErrorStream(true);

            // --- Timer Start ---
            long startTime = System.nanoTime();
            logger.info("Executing Infer command...");

            final int maxAttempts = 2; // Retry once if it fails
            StringBuilder output = new StringBuilder();

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                Process process = pb.start();
                output.setLength(0); // Clear output for each attempt
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    reader.lines().forEach(line -> output.append(line).append("\n"));
                }

                // Handle timeout: this should exit immediately, regardless of attempts.
                if (!process.waitFor(INFER_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    throw new MemoizationAnalysisException("Infer analysis timed out after " + INFER_TIMEOUT_MINUTES + " minutes.");
                }

                int exitCode = process.exitValue();
                if (exitCode == 0) {
                    logger.info("Infer analysis succeeded on attempt {}.", attempt);
                    
                    // --- Timer End & Logging ---
                    long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
                    logger.info("Infer analysis completed in {} ms.", durationMillis);

                    return parseInferResults(tempDir.resolve("report.json").toString(), bugType, analysisFlag);
                }

                // Handle non-timeout failure
                logger.warn("Infer analysis failed on attempt {}/{} with exit code {}.", attempt, maxAttempts, exitCode);
            }

            throw new MemoizationAnalysisException(String.format(
            "Infer failed on all %d attempts. Full output:\n%s",
            maxAttempts, output));

        } catch (Exception e) {
            throw new MemoizationAnalysisException("Failed to run Infer analysis with flag " + analysisFlag, e);
        } finally {
            cleanupDirectory(tempDir);
        }
    }

    private Set<String> parseInferResults(String reportPath, String bugType, String analysisFlag) throws IOException {
        Set<String> signatures = new HashSet<>();
        File reportFile = new File(reportPath);
        if (!reportFile.exists()) {
            logger.warn("Infer report file not found: {}", reportPath);
            return signatures;
        }
        JsonNode report = objectMapper.readTree(reportFile);

        issueLoop:
        for (JsonNode issue : report) {
            if (bugType.equals(issue.get("bug_type").asText())) {

                // --- Post-processing for impurity analysis ---
                if ("--impurity-only".equals(analysisFlag) && issue.has("bug_trace")) {
                    if (isSafeToIgnore(issue.get("bug_trace"))) {
                        // All side-effects were whitelisted. Skip this method.
                        logger.info("Ignoring impure method '{}' because its side-effects are on the whitelist.", issue.get("procedure").asText());
                        continue issueLoop;
                    }
                }

                // If we reach here, the method is genuinely impure (for --impurity-only). For --purity-only, it is pure.
                String sootUpSignature = parseInferProcedureToSootSignature(issue.get("procedure").asText());
                if (sootUpSignature != null) {
                    signatures.add(sootUpSignature);
                }
            }
        }
        return signatures;
    }

    private boolean isSafeToIgnore(JsonNode bugTrace) {
        if (bugTrace.isEmpty() || !bugTrace.isArray()) {
            return false; // Cannot verify, so it's not safe to ignore.
        }

        for (JsonNode traceElement : bugTrace) {
            String description = traceElement.path("description").asText("");
            String prefix = "call to skipped function ";

            if (description.startsWith(prefix)) {
                String skippedMethod = parseSkippedMethod(description);
                if (skippedMethod == null || !ALLOWED_SKIPPED_METHODS.contains(skippedMethod)) {
                    // Found a skipped call that is NOT on the whitelist. Not safe.
                    return false;
                }
            } else {
                // Found a trace that isn't a skipped call at all. Not safe.
                return false;
            }
        }

        // If we looped through all traces and none failed the checks, it's safe to ignore.
        return true;
    }

    private String parseSkippedMethod(String description) {
        try {
            String prefix = "call to skipped function ";
            String suffix = " occurs here";
            
            int startIndex = description.indexOf(prefix) + prefix.length();
            int endIndex = description.lastIndexOf(suffix);

            if (startIndex < prefix.length() || endIndex == -1) return null;

            String fullSignature = description.substring(startIndex, endIndex);
            int firstSpace = fullSignature.indexOf(' ');
            
            // Remove the return type (e.g., "void ") to get the canonical signature
            return (firstSpace != -1) ? fullSignature.substring(firstSpace + 1) : fullSignature;
        } catch (Exception e) {
            logger.warn("Could not parse skipped method from description: '{}'", description, e);
            return null;
        }
    }

    /**
     * Parses the procedure string from an Infer report directly into a Soot signature string.
     * This is more efficient than creating an intermediate MethodInfo object.
     *
     * @param procedure Example: "com.example.MyClass.myMethod(int,java.lang.String):void"
     * @return A Soot signature string, e.g., "<com.example.MyClass: void myMethod(int,java.lang.String)>", or null if parsing fails.
     */
    private String parseInferProcedureToSootSignature(String procedure) {
        try {
            int returnTypeSeparator = procedure.lastIndexOf(':');
            if (returnTypeSeparator == -1) return null;

            String methodPart = procedure.substring(0, returnTypeSeparator);
            String returnType = procedure.substring(returnTypeSeparator + 1);

            int methodSeparator = methodPart.lastIndexOf('.');
            if (methodSeparator == -1) return null;

            String className = methodPart.substring(0, methodSeparator);
            String methodSignatureWithParams = methodPart.substring(methodSeparator + 1);

            int paramsStart = methodSignatureWithParams.indexOf('(');
            String methodName = (paramsStart != -1) ? methodSignatureWithParams.substring(0, paramsStart) : methodSignatureWithParams;
            String params = (paramsStart != -1) ? methodSignatureWithParams.substring(paramsStart + 1, methodSignatureWithParams.length() - 1) : "";

            // Directly format into the Soot signature string
            return String.format("<%s: %s %s(%s)>", className, returnType, methodName, params);

        } catch (Exception e) {
            logger.warn("Could not parse Infer procedure string to Soot signature: {}", procedure, e);
            return null;
        }
    }

    /**
     * Parses the procedure string from an Infer report into a MethodInfo object.
     * This object will contain the essential fields for comparison (className and signature)
     * and default values for fields that Infer does not provide.
     *
     * @param procedure Example: "com.example.MyClass.myMethod(int,java.lang.String):void"
     * @return A MethodInfo object, or null if parsing fails.
     */
    private MethodInfo parseInferProcedureToMethodInfoObj(String procedure) {
        try {
            // Split the procedure into the method part and the return type part
            // Example: "MyClass.myMethod(int)" and "void"
            int returnTypeSeparator = procedure.lastIndexOf(':');
            if (returnTypeSeparator == -1) return null;
            
            String methodPart = procedure.substring(0, returnTypeSeparator);
            String returnType = procedure.substring(returnTypeSeparator + 1);

            // Split the method part into the class name and the method signature
            // Example: "MyClass" and "myMethod(int)"
            int methodSeparator = methodPart.lastIndexOf('.');
            if (methodSeparator == -1) return null;

            String className = methodPart.substring(0, methodSeparator);
            String methodSignature = methodPart.substring(methodSeparator + 1);
            
            // Extract the method name from the signature
            int paramsStart = methodSignature.indexOf('(');
            String methodName = (paramsStart != -1) ? methodSignature.substring(0, paramsStart) : methodSignature;

            // Extract parameter types from the signature
            String[] parameterTypes = new String[0]; // Default to empty array
            if (paramsStart != -1) {
                int paramsEnd = methodSignature.lastIndexOf(')');
                if (paramsEnd > paramsStart) {
                    String paramsString = methodSignature.substring(paramsStart + 1, paramsEnd);
                    if (!paramsString.isEmpty()) {
                        parameterTypes = paramsString.split(",");
                    }
                }
            }

            return new MethodInfo(
                className,      // Essential for equals()
                methodName,     
                returnType,     
                parameterTypes
            );

        } catch (Exception e) {
            logger.warn("Could not parse Infer procedure string: {}", procedure, e);
            return null;
        }
    }
    
    private void checkInferAvailability() throws MemoizationAnalysisException {
        try {
            ProcessBuilder pb = new ProcessBuilder("infer", "--version");
            Process process = pb.start();
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new MemoizationAnalysisException("Infer is not installed or not in the system's PATH.");
            }
        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MemoizationAnalysisException("Failed to check for Infer availability.", e);
        }
    }    
    
    private void cleanupDirectory(Path dir) {
        if (dir != null && Files.exists(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            } catch (IOException e) {
                logger.warn("Failed to cleanup temporary directory: {}", dir.toAbsolutePath(), e);
            }
        }
    }
}

/**
 * TODO:
 * add support for android projects, i.e. maven or gradle instead of javac
    * first check if infer working fine with maven
 * add support for kotlinc
 */