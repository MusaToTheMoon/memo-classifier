package dev.memoization.classifier.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.MethodInfo;
import dev.memoization.classifier.ProjectType;
import dev.memoization.classifier.PurityAnalyzer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.nio.file.StandardCopyOption;

/**
 * An implementation of PurityAnalyzer that uses Facebook's Infer tool.
 */
public class InferPurityAnalyzer implements PurityAnalyzer {

    private static final Logger logger = LoggerFactory.getLogger(InferPurityAnalyzer.class);
    private static final int INFER_TIMEOUT_MINUTES = 10;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final Set<String> ALLOWED_SKIPPED_METHODS = Set.of(); // empty for now. Store stdlib methods that are pure.

    @Override
    public Set<String> getImpureMethods(String projectPath, ProjectType projectType) throws MemoizationAnalysisException {
        logger.info("Running Infer --impurity analysis...");
        return runInfer(projectPath, "--impurity-only", "IMPURE_FUNCTION", projectType);
    }

    @Override
    public Set<String> getPureMethods(String projectPath, ProjectType projectType) throws MemoizationAnalysisException {
        logger.info("Running Infer --purity analysis...");
        return runInfer(projectPath, "--purity-only", "PURE_FUNCTION", projectType);
    }

    private Set<String> runInfer(String projectPath, String analysisFlag, String bugType, ProjectType projectType) throws MemoizationAnalysisException {
        logger.info("Starting Infer analysis with flag: {}", analysisFlag);
        
        // To handle the case of KOTLIN_JAVA_GRADLE_ANDROID, we need to call this method twice.
        if (projectType == ProjectType.KOTLIN_JAVA_GRADLE_ANDROID) {
            Set<String> combinedSignatures = new HashSet<>();
            combinedSignatures = runInfer(projectPath, analysisFlag, bugType, ProjectType.JAVA_GRADLE_ANDROID);
            combinedSignatures.addAll(runInfer(projectPath, analysisFlag, bugType, ProjectType.KOTLIN_GRADLE_ANDROID));
            return combinedSignatures;
        }

        Path inferOutputDir = null;
        // FIX 1: Declare a separate temp directory for AAR extraction.
        Path aarExtractionDir = null; 
        try {
            checkInferAvailability();
            inferOutputDir = Files.createTempDirectory("infer-analysis-");
            String outputDirPath = inferOutputDir.toAbsolutePath().toString();

            if (projectType == null) {
                projectType = detectProjectType(projectPath);
                logger.info("Detected project type: {}", projectType);
            }

            List<String> command = new ArrayList<>(List.of("infer", "run", analysisFlag, "--results-dir", outputDirPath, "--"));
            
            // Set<String> combinedSignatures = new HashSet<>();            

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
                case JAVA_GRADLE_ANDROID:
                    setupJavaGradleAndroidBuild(command);
                    break;
                case KOTLIN_GRADLE_ANDROID:
                    // FIX 2: Create the AAR directory here so its lifecycle is tied to the whole run.
                    aarExtractionDir = Files.createTempDirectory("infer-android-libs-");
                    try {
                        setupKotlinGradleAndroidBuild(command, projectPath, aarExtractionDir);
                    } catch (MemoizationAnalysisException e) {
                        if (e.getMessage().contains("No .kt files found in the project's main source directory.")) {
                            return new HashSet<>();
                        } else {throw e;}
                    }
                    break;
                case KOTLIN_JAVA_GRADLE_ANDROID:
                    // combinedSignatures = runInfer(projectPath, analysisFlag, bugType, ProjectType.JAVA_GRADLE_ANDROID);
                    // combinedSignatures.addAll(runInfer(projectPath, analysisFlag, bugType, ProjectType.KOTLIN_GRADLE_ANDROID));
                    // return combinedSignatures;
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

            long startTime = System.nanoTime();
            logger.info("Executing Infer command...");

            final int maxAttempts = 2;
            StringBuilder output = new StringBuilder();

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                Process process = pb.start();
                output.setLength(0);
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    reader.lines().forEach(line -> output.append(line).append("\n"));
                }

                if (!process.waitFor(INFER_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                    process.destroyForcibly();
                    throw new MemoizationAnalysisException("Infer analysis timed out after " + INFER_TIMEOUT_MINUTES + " minutes.");
                }

                int exitCode = process.exitValue();
                if (exitCode == 0) {
                    logger.info("Infer analysis succeeded on attempt {}.", attempt);
                    long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
                    logger.info("Infer analysis completed in {} ms.", durationMillis);
                    return parseInferResults(inferOutputDir.resolve("report.json").toString(), bugType, analysisFlag);
                }

                logger.warn("Infer analysis failed on attempt {}/{} with exit code {}.", attempt, maxAttempts, exitCode);
            }

            throw new MemoizationAnalysisException(String.format(
                "Infer failed on all %d attempts. Full output:\n%s", maxAttempts, output));

        } catch (Exception e) {
            throw new MemoizationAnalysisException("Failed to run Infer analysis with flag " + analysisFlag, e);
        } finally {
            // FIX 3: Clean up both temporary directories after the process is finished.
            cleanupDirectory(inferOutputDir);
            cleanupDirectory(aarExtractionDir);
        }
    }

    // A helper method to cleanup directories safely.
    private void cleanupDirectory(Path dir) {
        if (dir != null && Files.exists(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.delete(path);
                    } catch (IOException e) {
                        logger.error("Failed to delete path during cleanup: {}", path, e);
                    }
                });
            } catch (IOException e) {
                logger.error("Failed to cleanup temporary directory: {}", dir, e);
            }
        }
    }
    
    // FIX 4: The method signature is changed to accept the temporary directory path.
    private void setupKotlinGradleAndroidBuild(List<String> command, String projectPath, Path aarTempDir) throws MemoizationAnalysisException {
        logger.info("Setting up Kotlin Gradle Android build command");
        File initScript = null;

        try {
            // --- Step 0: Clean Previous Builds ---
            runCommand(projectPath, "./gradlew", "clean");

            // --- Step 1: Setup Environment Variables ---
            String androidHome = findAndroidHome();
            String compileSdkVersion = findCompileSdkVersion(projectPath);
            String androidJar = Paths.get(androidHome, "platforms", "android-" + compileSdkVersion, "android.jar").toString();
            if (!Files.exists(Paths.get(androidJar))) {
                throw new MemoizationAnalysisException("android.jar not found at: " + androidJar);
            }
            logger.info("Using android.jar: {}", androidJar);

            // --- Step 2: Run Gradle to Generate R.class ---
            logger.info("Running './gradlew :app:assembleDebug' to generate R.class and other artifacts...");
            runCommand(projectPath, "./gradlew", "-q", ":app:assembleDebug");

            String rJarPath;
            try (Stream<Path> rJarStream = Files.walk(Paths.get(projectPath, "app", "build"))) {
                rJarPath = rJarStream
                        .filter(p -> p.toString().endsWith("R.jar"))
                        .map(Path::toString)
                        .findFirst()
                        .orElseThrow(() -> new MemoizationAnalysisException("R.jar not found after Gradle run."));
            }
            logger.info("Found R.jar at: {}", rJarPath);

            // --- Step 3: Rebuild the Classpath from Gradle's Output ---
            logger.info("Processing classpath: extracting code from .aar files...");
            initScript = createInitGradleScript();
            String rawClasspath = runCommand(projectPath, "./gradlew", "-q", "--init-script", initScript.getAbsolutePath(), "printClasspath");

            // Use the provided aarTempDir instead of creating a local one.
            StringBuilder processedClasspath = new StringBuilder();

            for (String path : rawClasspath.split(File.pathSeparator)) {
                if (path.endsWith(".aar")) {
                    File classesJar = new File(aarTempDir.toFile(), Paths.get(path).getFileName().toString().replace(".aar", ".jar"));
                    try (java.util.zip.ZipFile aarFile = new java.util.zip.ZipFile(new File(path))) {
                        java.util.zip.ZipEntry classesEntry = aarFile.getEntry("classes.jar");
                        if (classesEntry != null) {
                            try (InputStream in = aarFile.getInputStream(classesEntry)) {
                                Files.copy(in, classesJar.toPath(), StandardCopyOption.REPLACE_EXISTING);
                                processedClasspath.append(File.pathSeparator).append(classesJar.getAbsolutePath());
                            }
                        }
                    }
                } else if (path.endsWith(".jar")) {
                    processedClasspath.append(File.pathSeparator).append(path);
                }
            }
            logger.info("Classpath processed successfully.");

            // --- Step 4: Find Kotlin source files ---
            // FIX 5: Search for sources only in 'app/src/main' to exclude test files.
            List<String> kotlinFiles;
            Path mainSrcDir = Paths.get(projectPath, "app", "src", "main");
            try (Stream<Path> walk = Files.walk(mainSrcDir)) {
                kotlinFiles = walk.map(Path::toString).filter(f -> f.endsWith(".kt")).collect(Collectors.toList());
            }
            if (kotlinFiles.isEmpty()) {
                throw new MemoizationAnalysisException("No .kt files found in the project's main source directory.");
            }

            // Find Java source files as well.
            List<String> javaFiles;
            try (Stream<Path> walk = Files.walk(mainSrcDir)) {
                javaFiles = walk.map(Path::toString).filter(f -> f.endsWith(".java")).collect(Collectors.toList());
            }

            // --- Step 5: Construct the final kotlinc command ---
            String finalClasspath = androidJar + File.pathSeparator + rJarPath + processedClasspath.toString();
            Path outputDir = Paths.get(projectPath, "build", "classes", "kotlin", "main");
            Files.createDirectories(outputDir);

            command.add("kotlinc");
            command.add("-cp");
            command.add(finalClasspath);
            command.addAll(kotlinFiles);
            if (!javaFiles.isEmpty()) {command.addAll(javaFiles);}
            command.add("-d");
            command.add(outputDir.toString());

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MemoizationAnalysisException("Error during Kotlin Gradle Android project setup", e);
        } finally {
            // FIX 6: Removed the premature cleanup of the temp directory.
            // It is now handled by the calling `runInfer` method.
            if (initScript != null) {
                initScript.delete();
            }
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
            if (isAndroidProject(projectPath)) {
                if (hasKotlinSources(projectPath)) {
                    return ProjectType.KOTLIN_GRADLE_ANDROID;
                } else {
                    return ProjectType.JAVA_GRADLE_ANDROID;
                }
            }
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
     * Checks if the project is an Android project by looking for AndroidManifest.xml.
     */
    private boolean isAndroidProject(String projectPath) {
        return Files.exists(Paths.get(projectPath, "app", "src", "main", "AndroidManifest.xml"));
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
            logger.info("Running 'mvn dependency:copy-dependencies'...");
            ProcessBuilder depBuilder = new ProcessBuilder("mvn", "dependency:copy-dependencies");
            depBuilder.directory(new File(projectPath));
            depBuilder.redirectErrorStream(true);
            Process depProcess = depBuilder.start();

            StringBuilder mvnOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(depProcess.getInputStream()))) {
                reader.lines().forEach(line -> mvnOutput.append(line).append("\n"));
            }

            if (!depProcess.waitFor(5, TimeUnit.MINUTES) || depProcess.exitValue() != 0) {
                throw new MemoizationAnalysisException("Failed to copy dependencies using Maven. Output:\n" + mvnOutput);
            }
            logger.info("Maven dependencies copied successfully.");

            Path targetClasses = Paths.get(projectPath, "target", "classes");
            Files.createDirectories(targetClasses);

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

            List<String> kotlinFiles;
            try (Stream<Path> walk = Files.walk(Paths.get(projectPath, "src"))) {
                kotlinFiles = walk.map(Path::toString)
                                  .filter(f -> f.endsWith(".kt"))
                                  .collect(Collectors.toList());
            }
            if (kotlinFiles.isEmpty()) {
                throw new MemoizationAnalysisException("No .kt files found in the project.");
            }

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

            logger.info("Running './gradlew printClasspath' to get project classpath...");
            ProcessBuilder cpBuilder = new ProcessBuilder("./gradlew", "-q", "--init-script", initScript.getAbsolutePath(), "printClasspath");
            cpBuilder.directory(new File(projectPath));
            
            Process cpProcess = cpBuilder.start();
            
            StringBuilder classpathOutput = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(cpProcess.getInputStream()))) {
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

            Path outputDir = Paths.get(projectPath, "build", "classes", "kotlin", "main");
            Files.createDirectories(outputDir);

            List<String> kotlinFiles;
            try (Stream<Path> walk = Files.walk(Paths.get(projectPath, "src"))) {
                kotlinFiles = walk.map(Path::toString)
                                  .filter(f -> f.endsWith(".kt"))
                                  .collect(Collectors.toList());
            }
            if (kotlinFiles.isEmpty()) {
                throw new MemoizationAnalysisException("No .kt files found in the project's src directory.");
            }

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
     * Sets up build command for Java Gradle Android projects.
     */
    private void setupJavaGradleAndroidBuild(List<String> command) {
        logger.info("Setting up Java Gradle Android build command.");
        command.add("./gradlew");
        command.add("clean");
        command.add("assembleDebug");
    }

    private String findAndroidHome() throws MemoizationAnalysisException {
        String androidHome = System.getenv("ANDROID_HOME");
        if (androidHome != null && !androidHome.isEmpty() && Files.isDirectory(Paths.get(androidHome))) {
            logger.info("Using ANDROID_HOME from environment variable: {}", androidHome);
            return androidHome;
        }
        throw new MemoizationAnalysisException("ANDROID_HOME environment variable is not set or does not point to a valid directory. Please set it to your Android SDK location.");
    }

    private String findCompileSdkVersion(String projectPath) throws IOException, MemoizationAnalysisException {
        List<Path> buildFiles = List.of(
            Paths.get(projectPath, "app", "build.gradle"),
            Paths.get(projectPath, "app", "build.gradle.kts")
        );

        Pattern pattern = Pattern.compile("\\s*targetSdk(?:Version)?\\s*=?\\s*(\\d+)");

        for (Path buildFile : buildFiles) {
            if (Files.exists(buildFile)) {
                try (Stream<String> lines = Files.lines(buildFile)) {
                    Optional<String> version = lines
                        .map(pattern::matcher)
                        .filter(Matcher::find)
                        .map(matcher -> matcher.group(1))
                        .findFirst();
                    if (version.isPresent()) {
                        logger.info("Found targetSdk '{}' in {}", version.get(), buildFile);
                        return version.get();
                    }
                }
            }
        }
        
        logger.warn("targetSdk not found, falling back to compileSdk.");
        Pattern compileSdkPattern = Pattern.compile("\\s*compileSdk(?:Version)?\\s*=?\\s*(\\d+)");
        for (Path buildFile : buildFiles) {
            if (Files.exists(buildFile)) {
                try (Stream<String> lines = Files.lines(buildFile)) {
                    Optional<String> version = lines
                        .map(compileSdkPattern::matcher)
                        .filter(Matcher::find)
                        .map(matcher -> matcher.group(1))
                        .findFirst();
                    if (version.isPresent()) {
                        logger.info("Found compileSdk '{}' in {}", version.get(), buildFile);
                        return version.get();
                    }
                }
            }
        }

        throw new MemoizationAnalysisException("Could not determine compileSdkVersion or targetSdkVersion from build.gradle or build.gradle.kts.");
    }

    private File createInitGradleScript() throws IOException {
        File initScript = File.createTempFile("init", ".gradle.kts");
        try (PrintWriter writer = new PrintWriter(initScript)) {
            writer.println("allprojects {");
            writer.println("    if (project.name == \"app\") {");
            writer.println("        tasks.register(\"printClasspath\") {");
            writer.println("            doLast {");
            writer.println("                val classpath = configurations.getByName(\"debugRuntimeClasspath\").joinToString(separator = System.getProperty(\"path.separator\")) { it.absolutePath }");
            writer.println("                println(classpath)");
            writer.println("            }");
            writer.println("        }");
            writer.println("    }");
            writer.println("}");
        }
        return initScript;
    }

    private String runCommand(String workingDir, String... command) throws IOException, InterruptedException, MemoizationAnalysisException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(new File(workingDir));
        Process process = pb.start();

        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            reader.lines().forEach(line -> output.append(line).append(System.lineSeparator()));
        }

        StringBuilder error = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
            reader.lines().forEach(line -> error.append(line).append(System.lineSeparator()));
        }

        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new MemoizationAnalysisException("Command timed out: " + String.join(" ", command));
        }

        if (process.exitValue() != 0) {
            throw new MemoizationAnalysisException(
                "Command failed with exit code " + process.exitValue() + ": " + String.join(" ", command) +
                "\nOutput:\n" + output + "\nError:\n" + error
            );
        }
        return output.toString().trim();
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
}