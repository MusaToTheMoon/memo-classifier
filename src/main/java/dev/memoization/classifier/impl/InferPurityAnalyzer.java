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

    /**
     * Enum to represent different project types and their build strategies.
     */
    private enum ProjectType {
        JAVA_MAVEN,
        KOTLIN_MAVEN,
        JAVA_GRADLE,
        KOTLIN_GRADLE,
        STANDALONE_JAVA
    }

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

            // Detect project type and setup appropriate build command
            ProjectType projectType = detectProjectType(projectPath);
            logger.info("Detected project type: {}", projectType);

            List<String> command = new ArrayList<>(List.of("infer", "run", analysisFlag, "--results-dir", outputDir, "--"));

            // System.out.println(projectType);
            // System.exit(0);
            switch (projectType) {
                case JAVA_MAVEN:
                    setupJavaMavenBuild(command);
                    break;
                case KOTLIN_MAVEN:
                    setupKotlinMavenBuild(command, projectPath);
                    break;
                case JAVA_GRADLE:
                    setupJavaGradleBuild(command);
                    break;
                case KOTLIN_GRADLE:
                    setupKotlinGradleBuild(command, projectPath);
                    break;
                case STANDALONE_JAVA:
                    if (!setupStandaloneJavaBuild(command, projectPath)) {
                        return new HashSet<>();
                    }
                    break;
                default:
                    throw new MemoizationAnalysisException("Unsupported project type: " + projectType);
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

    /**
     * Detects the project type based on file structure and contents.
     */
    private ProjectType detectProjectType(String projectPath) throws IOException {
        File pomFile = new File(projectPath, "pom.xml");
        File buildGradle = new File(projectPath, "build.gradle");
        File buildGradleKts = new File(projectPath, "build.gradle.kts");
        File settingsGradle = new File(projectPath, "settings.gradle");
        File settingsGradleKts = new File(projectPath, "settings.gradle.kts");

        boolean isMaven = pomFile.exists();
        boolean isGradle = buildGradle.exists() || buildGradleKts.exists() || settingsGradle.exists() || settingsGradleKts.exists();

        if (isMaven) {
            // Maven project - check if it's Java or Kotlin
            if (hasKotlinSources(projectPath)) {
                return ProjectType.KOTLIN_MAVEN;
            } else {
                return ProjectType.JAVA_MAVEN;
            }
        } else if (isGradle) {
            // Gradle project - check if it's Java or Kotlin
            if (hasKotlinSources(projectPath)) {
                return ProjectType.KOTLIN_GRADLE;
            } else {
                return ProjectType.JAVA_GRADLE;
            }
        } else {
            // No Maven or Gradle, assume standalone .java file
            return ProjectType.STANDALONE_JAVA;
        }
    }

    /**
     * Checks if the project contains Kotlin source files.
     */
    private boolean hasKotlinSources(String projectPath) throws IOException {
        Path srcPath = Paths.get(projectPath, "src");
        if (!Files.exists(srcPath)) {
            return false;
        }

        try (Stream<Path> walk = Files.walk(srcPath)) {
            return walk.anyMatch(path -> path.toString().endsWith(".kt"));
        }
    }

    /**
     * Sets up build command for Java Maven projects.
     */
    private void setupJavaMavenBuild(List<String> command) {
        logger.info("Setting up Java Maven build command");
        command.add("mvn");
        command.add("clean");
        command.add("package");
    }

    /**
     * Sets up build command for Kotlin Maven projects.
     * Uses Maven to handle the Kotlin compilation properly.
     */
    private void setupKotlinMavenBuild(List<String> command, String projectPath) throws MemoizationAnalysisException {
        logger.info("Setting up Kotlin Maven build command");
        
        try {
            // Step 1: Run 'mvn dependency:copy-dependencies'
            logger.info("Running 'mvn dependency:copy-dependencies'...");
            ProcessBuilder depBuilder = new ProcessBuilder("mvn", "dependency:copy-dependencies");
            depBuilder.directory(new File(projectPath));
            depBuilder.redirectErrorStream(true);
            Process depProcess = depBuilder.start();

            // Capture output for debugging
            StringBuilder mvnOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(depProcess.getInputStream()))) {
                reader.lines().forEach(line -> mvnOutput.append(line).append("\n"));
            }

            if (!depProcess.waitFor(5, TimeUnit.MINUTES) || depProcess.exitValue() != 0) {
                throw new MemoizationAnalysisException("Failed to copy dependencies using Maven. Output:\n" + mvnOutput);
            }
            logger.info("Maven dependencies copied successfully.");

            // Step 2: Create target/classes directory
            Path targetClasses = Paths.get(projectPath, "target", "classes");
            Files.createDirectories(targetClasses);

            // Step 3: Construct classpath from copied dependencies
            Path dependencyDir = Paths.get(projectPath, "target", "dependency");
            String classpath;
            if (Files.exists(dependencyDir) && Files.isDirectory(dependencyDir)) {
                try (Stream<Path> walk = Files.walk(dependencyDir)) {
                    classpath = walk.filter(p -> p.toString().endsWith(".jar"))
                                    .map(Path::toString)
                                    .collect(Collectors.joining(File.pathSeparator));
                }
            } else {
                logger.warn("Dependency directory not found, classpath will be empty.");
                classpath = "";
            }

            // Step 4: Find all .kt source files
            List<String> kotlinFiles;
            try (Stream<Path> walk = Files.walk(Paths.get(projectPath, "src"))) {
                kotlinFiles = walk.map(Path::toString)
                                  .filter(f -> f.endsWith(".kt"))
                                  .collect(Collectors.toList());
            }
            if (kotlinFiles.isEmpty()) {
                throw new MemoizationAnalysisException("No .kt files found in the project.");
            }

            // Step 5: Construct the kotlinc command
            command.add("kotlinc");
            if (!classpath.isEmpty()) {
                command.add("-cp");
                command.add(classpath);
            }
            command.addAll(kotlinFiles);
            command.add("-d");
            command.add(targetClasses.toString());

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MemoizationAnalysisException("Error during Kotlin project setup", e);
        }
    }

    /**
     * Sets up build command for Kotlin Gradle projects using a dynamic classpath discovery.
     */
    private void setupKotlinGradleBuild(List<String> command, String projectPath) throws MemoizationAnalysisException {
        logger.info("Setting up dynamic Kotlin Gradle build command");
        File initScript = null;
        try {
            // Step 1: Create the init.gradle.kts script to print the classpath
            initScript = File.createTempFile("init", ".gradle.kts");
            try (PrintWriter writer = new PrintWriter(initScript)) {
                writer.println("allprojects {");
                writer.println("    tasks.register(\"printClasspath\") {");
                writer.println("        doLast {");
                writer.println("            val classpath = configurations.getByName(\"runtimeClasspath\").files.joinToString(separator = System.getProperty(\"path.separator\"))");
                writer.println("            println(classpath)");
                writer.println("        }");
                writer.println("    }");
                writer.println("}");
            }

            // Step 2: Run Gradle to get the classpath string
            logger.info("Running './gradlew printClasspath' to get project classpath...");
            ProcessBuilder cpBuilder = new ProcessBuilder("./gradlew", "-q", "--init-script", initScript.getAbsolutePath(), "printClasspath");
            cpBuilder.directory(new File(projectPath));
            
            Process cpProcess = cpBuilder.start();
            
            StringBuilder classpathOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(cpProcess.getInputStream()))) {
                // The output might have a trailing newline, which we'll trim later.
                classpathOutput.append(reader.lines().collect(Collectors.joining()));
            }

            StringBuilder errorOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(cpProcess.getErrorStream()))) {
                reader.lines().forEach(line -> errorOutput.append(line).append("\n"));
            }

            if (!cpProcess.waitFor(5, TimeUnit.MINUTES) || cpProcess.exitValue() != 0) {
                throw new MemoizationAnalysisException("Failed to get classpath from Gradle. Error:\n" + errorOutput);
            }
            String classpath = classpathOutput.toString().trim();
            logger.info("Successfully retrieved classpath from Gradle.");

            // Step 3: Define and create the output directory for kotlinc
            Path outputDir = Paths.get(projectPath, "build", "classes", "kotlin", "main");
            Files.createDirectories(outputDir);

            // Step 4: Find all .kt source files dynamically
            List<String> kotlinFiles;
            try (Stream<Path> walk = Files.walk(Paths.get(projectPath, "src"))) {
                kotlinFiles = walk.map(Path::toString)
                                  .filter(f -> f.endsWith(".kt"))
                                  .collect(Collectors.toList());
            }
            if (kotlinFiles.isEmpty()) {
                throw new MemoizationAnalysisException("No .kt files found in the project's src directory.");
            }

            // Step 5: Construct the final kotlinc command for infer to capture
            command.add("kotlinc");
            if (!classpath.isEmpty()) {
                command.add("-cp");
                command.add(classpath);
            }
            command.addAll(kotlinFiles);
            command.add("-d");
            command.add(outputDir.toString());

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MemoizationAnalysisException("Error during Kotlin Gradle project setup", e);
        } finally {
            if (initScript != null) {
                initScript.delete();
            }
        }
    }

    /**
     * Sets up build command for Java Gradle projects.
     */
    private void setupJavaGradleBuild(List<String> command) {
        logger.info("Setting up Java Gradle build command using shell to preserve environment.");
        command.add("./gradlew");
        command.add("clean");
        command.add("build");
    }

    /**
     * Sets up build command for standalone Java projects.
     * Returns false if no Java files are found.
     */
    private boolean setupStandaloneJavaBuild(List<String> command, String projectPath) throws IOException {
        logger.info("Setting up standalone Java build command");
        
        try (Stream<Path> walk = Files.walk(Paths.get(projectPath))) {
            List<String> javaFiles = walk.map(Path::toString)
                    .filter(f -> f.endsWith(".java"))
                    .collect(Collectors.toList());
            
            if (javaFiles.isEmpty()) {
                logger.warn("No .java files found in {}. Skipping Infer analysis.", projectPath);
                return false;
            }
            
            command.add("javac");
            command.addAll(javaFiles);
            return true;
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