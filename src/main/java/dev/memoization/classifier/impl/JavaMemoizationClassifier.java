package dev.memoization.classifier.impl;

import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.MemoizationClassifier;
import dev.memoization.classifier.PurityAnalyzer;
import dev.memoization.classifier.ProjectType;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sootup.java.bytecode.inputlocation.ApkAnalysisInputLocation;
import sootup.core.inputlocation.AnalysisInputLocation;
import sootup.core.model.Body;
// import sootup.core.model.SootClass;
import sootup.core.model.SootMethod;
import sootup.core.model.SourceType;
import sootup.core.signatures.FieldSignature;
// import sootup.core.types.Type;
// import sootup.core.signatures.MethodSignature;
import sootup.java.bytecode.frontend.inputlocation.JavaClassPathAnalysisInputLocation;
import sootup.java.bytecode.frontend.inputlocation.JrtFileSystemAnalysisInputLocation;
import sootup.java.bytecode.frontend.inputlocation.OTFCompileAnalysisInputLocation;
import sootup.java.core.JavaSootClass;
import sootup.java.core.JavaSootField;
import sootup.java.core.views.JavaView;
import sootup.core.transform.BodyInterceptor;
import sootup.core.types.ClassType;
// import sootup.java.frontend.inputlocation.JavaSourcePathAnalysisInputLocation;
import net.dongliu.apk.parser.ApkFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.io.File;

import sootup.core.jimple.common.ref.JFieldRef;
import sootup.core.jimple.common.ref.JInstanceFieldRef;
import sootup.core.jimple.common.ref.JStaticFieldRef;
import sootup.core.jimple.common.stmt.Stmt;
// import sootup.core.model.Unit;
import sootup.core.jimple.basic.Value;
import sootup.core.jimple.common.ref.Ref;


public class JavaMemoizationClassifier implements MemoizationClassifier {

    

    private static final Logger logger = LoggerFactory.getLogger(JavaMemoizationClassifier.class);
    private final PurityAnalyzer purityAnalyzer;
    private JavaView view;

    // Pattern to extract parameters from Soot signature: <class: returnType
    // methodName(param1,param2,...)>
    private static final Pattern SOOT_SIGNATURE_PATTERN = Pattern.compile("<(.+): (.+) (.+)\\((.*)\\)>");

    // Set of known immutable types
    private static final Set<String> IMMUTABLE_TYPES = Set.of(
            // Primitives
            "boolean", "byte", "short", "int", "long", "float", "double", "char",
            // Primitive wrappers
            "java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
            "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.lang.Character",
            // Common immutable classes
            "java.lang.String", "java.math.BigDecimal", "java.math.BigInteger",
            "java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime",
            "java.time.ZonedDateTime", "java.time.Instant", "java.util.UUID");

    public JavaMemoizationClassifier(PurityAnalyzer purityAnalyzer) {
        this.purityAnalyzer = purityAnalyzer;
    }

    // Maven-generated JARs: findApplicationPackage() requires Maven-generated JAR
    private List<JavaSootClass> getUserClassesFromMavenJar(String jarPath) throws MemoizationAnalysisException {
        // Dynamically find the application's package name from the JAR
        String appPackage = findApplicationPackage(jarPath); // this method requires jar to be maven-generated
        logger.info("Dynamically identified application package as: {}", appPackage);


        AnalysisInputLocation jarLocation = new JavaClassPathAnalysisInputLocation(jarPath, SourceType.Application);
        // AnalysisInputLocation runtimeLocation = new JrtFileSystemAnalysisInputLocation(SourceType.Library);
        this.view = new JavaView(List.of(jarLocation));

        System.out.println("Total no. classes: " + this.view.getClasses().size());

        // Filter classes to only those in the identified application package
        List<JavaSootClass> userClasses = new ArrayList<>();
        this.view.getClasses().forEach(sc -> {
            if (sc.getName().startsWith(appPackage)) {
                userClasses.add(sc);
            }
        });

        logger.info("Found {} user classes to analyze in package {}", userClasses.size(), appPackage);

        return userClasses;
    }

    private List<JavaSootClass> getUserClassesFromGradleJar(String jarPath) throws MemoizationAnalysisException {
        String appPackage = findApplicationPackageGradle(jarPath);
        logger.info("Dynamically identified application package from Gradle JAR as: {}", appPackage);

        AnalysisInputLocation jarLocation = new JavaClassPathAnalysisInputLocation(jarPath, SourceType.Application);
        this.view = new JavaView(List.of(jarLocation));

        List<JavaSootClass> userClasses = new ArrayList<>();
        this.view.getClasses().forEach(sc -> {
            if (sc.getName().startsWith(appPackage)) {
                userClasses.add(sc);
            }
        });

        logger.info("Found {} user classes to analyze in package {}", userClasses.size(), appPackage);
        return userClasses;
    }

    private List<JavaSootClass> getUserClassesFromApk(String apkPath) throws MemoizationAnalysisException {
        logger.info("Analyzing APK file: {}", apkPath);

        String appPackage = findApplicationPackageGradleApk(apkPath);
        logger.info("Dynamically identified application package from APK as: {}", appPackage);

        Path path = Paths.get(apkPath);
        AnalysisInputLocation inputLocation = new ApkAnalysisInputLocation(path, SourceType.Application);
        this.view = new JavaView(List.of(inputLocation));

        List<JavaSootClass> userClasses = new ArrayList<>();
        this.view.getClasses().forEach(sc -> {
            if (sc.getName().startsWith(appPackage) && sc.isApplicationClass()) {
                userClasses.add(sc);
            }
        });

        logger.info("Found {} user classes to analyze in package {} from APK {}", userClasses.size(), appPackage, apkPath);
        return userClasses;
    }

    // Kotlin
    private List<JavaSootClass> getUserClassesFromGenericJar(String jarPath) throws MemoizationAnalysisException {
        logger.info("Analyzing generic JAR, treating all classes as application classes: {}", jarPath);
        // System.out.println("Analyzing generic JAR: " + jarPath);
        // System.exit(0);
        AnalysisInputLocation jarLocation = new JavaClassPathAnalysisInputLocation(jarPath, SourceType.Application);
        this.view = new JavaView(List.of(jarLocation));

        List<JavaSootClass> userClasses = new ArrayList<>();
        this.view.getClasses().forEach(sc -> {
            if (sc.isApplicationClass()) {
                userClasses.add(sc);
            }
        });

        logger.info("Found {} user classes to analyze in generic JAR {}", userClasses.size(), jarPath);
        return userClasses;
    }

    private List<JavaSootClass> getUserClassesFromDotJava(String dotJava) throws MemoizationAnalysisException {
        // SootUp/WALA needs a valid JDK to analyze even simple files.
        // This is now expected to be set by the runner script.
        String runtimeDir = System.getProperty("java_runtime_dir");
        if (runtimeDir == null || runtimeDir.isBlank()) {
            throw new MemoizationAnalysisException(
                    "System property 'java_runtime_dir' is not set. " +
                            "Please provide it via -Djava_runtime_dir=<path_to_jdk_home>");
        }
        logger.info("Using configured JDK for analysis: {}", runtimeDir);

        Path dotJavaPath = Paths.get(dotJava);

        // Use the provided path directly as the source location.
        AnalysisInputLocation sourceLocation = new OTFCompileAnalysisInputLocation(dotJavaPath);
        AnalysisInputLocation runtimeLocation = new JrtFileSystemAnalysisInputLocation();
        List<AnalysisInputLocation> inputLocations = Arrays.asList(sourceLocation, runtimeLocation);
        this.view = new JavaView(inputLocations);

        // Filter classes to only those defined in the source input location
        List<JavaSootClass> userClasses = new ArrayList<>();
        this.view.getClasses().forEach(sc -> {
            if (sc.isApplicationClass()) {
                userClasses.add(sc);
            }
        });

        // logger.info("Found {} user classes to analyze in {}", userClasses.size(), dotJavaPath);
        return userClasses;
    }

    @Override
    public FinalResult findMemoizableMethods(String projectPath, String filePath, ProjectType projectType) throws MemoizationAnalysisException {
        logger.info("Starting memoization analysis for source folder: {}", projectPath);

        // Step 1: Get the set of IMPURE Soot signatures from the analyzer.
        Set<String> impureSignatures = purityAnalyzer.getImpureMethods(projectPath, projectType);
        logger.info("Found {} impure methods via {}", impureSignatures.size(),
                purityAnalyzer.getClass().getSimpleName());

        // Step 2: Get user classes based on the input type (JAR or .java file)
        List<JavaSootClass> userClasses;
        if (filePath.toLowerCase().endsWith(".jar")) {
            if (isKotlinProject(projectPath)) {
                // System.out.println("KOTLIN FOOOOOO");
                // System.exit(0);
                userClasses = getUserClassesFromGenericJar(filePath); // Keep generic for Kotlin
            } else if (isGradleProject(projectPath)) {
                // System.out.println("GRADLE FOOOOOO");
                // System.exit(0);
                userClasses = getUserClassesFromGradleJar(filePath);
            } else {
                // System.out.println("MAVEN FOOOOOO");
                // System.exit(0);
                userClasses = getUserClassesFromMavenJar(filePath);
            }
        } else if (filePath.toLowerCase().endsWith(".java")) {
            userClasses = getUserClassesFromDotJava(filePath);
        } else if (filePath.toLowerCase().endsWith(".apk")) {
            userClasses = getUserClassesFromApk(filePath);
        } else {
            throw new MemoizationAnalysisException(
                "Unsupported file type: " + filePath + ". Only .jar, .java, and .apk files are supported.");
        }

        // Step 3: Perform analysis on the filtered user classes
        return performAnalysis(userClasses, impureSignatures);
    }

    private FinalResult performAnalysis(List<JavaSootClass> userClasses, Set<String> impureSignatures) {
        Set<String> pureMethods = new HashSet<>();
        Set<String> possiblyPureMethods = new HashSet<>();
        
        userClasses.forEach(sootClass -> {
            for (SootMethod method : sootClass.getMethods()) {
                String currentSignature = method.getSignature().toString();
                if (!impureSignatures.contains(currentSignature) && isMemoizable(currentSignature)) {
                    if (!readsMutableFields(method)) {
                        pureMethods.add(currentSignature);
                    } else {
                        possiblyPureMethods.add(currentSignature);
                    }
                }
            }
        });

        logger.info("Identified {} pure methods after filtering.", pureMethods.size());
        logger.info("Returning {} pure methods. Further memoization checks can be added here.", pureMethods.size());

        return new FinalResult(new ArrayList<>(pureMethods), new ArrayList<>(possiblyPureMethods));
    }

    private boolean isKotlinProject(String projectPath) {
        Path srcPath = Paths.get(projectPath, "src");
        if (!Files.exists(srcPath)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(srcPath)) {
            return walk.anyMatch(p -> p.toString().endsWith(".kt"));
        } catch (IOException e) {
            logger.warn("Error checking for Kotlin files, assuming not a Kotlin project.", e);
            return false;
        }
    }

    private boolean isGradleProject(String projectPath) {
        Path projectDir = Paths.get(projectPath);
        // Check for build.gradle, build.gradle.kts, settings.gradle, or settings.gradle.kts
        return Files.exists(projectDir.resolve("build.gradle")) ||
               Files.exists(projectDir.resolve("build.gradle.kts")) ||
               Files.exists(projectDir.resolve("settings.gradle")) ||
               Files.exists(projectDir.resolve("settings.gradle.kts"));
    }

    public String findApplicationPackageGradleApk(String apkPath) throws MemoizationAnalysisException {
        try (ApkFile apkFile = new ApkFile(new File(apkPath))) {
            String packageName = apkFile.getApkMeta().getPackageName();
            if (packageName != null && !packageName.isBlank()) {
                return packageName;
            }
        } catch (Exception e) {
            throw new MemoizationAnalysisException("Error reading APK: " + apkPath, e);
        }

        throw new MemoizationAnalysisException(
                "Could not determine application package for APK: " + apkPath
                        + ". No package name found in AndroidManifest.xml.");
    }

    // for Gradle-generated JARs
    private String findApplicationPackageGradle(String jarPath) throws MemoizationAnalysisException {
        try (JarFile jarFile = new JarFile(jarPath)) {
            java.util.jar.Manifest manifest = jarFile.getManifest();
            if (manifest != null) {
                String mainClass = manifest.getMainAttributes().getValue("Main-Class");
                if (mainClass != null && !mainClass.isBlank()) {
                    int lastDot = mainClass.lastIndexOf('.');
                    if (lastDot != -1) {
                        return mainClass.substring(0, lastDot);
                    }
                }
            }
        } catch (IOException e) {
            throw new MemoizationAnalysisException("Error reading JAR file to find application package: " + jarPath, e);
        }

        throw new MemoizationAnalysisException(
                "Could not determine application package for JAR: " + jarPath
                        + ". No 'Main-Class' attribute found in MANIFEST.MF.");
    }

    // maven-generated JARs
    private String findApplicationPackage(String jarPath) throws MemoizationAnalysisException {
        try (JarFile jarFile = new JarFile(jarPath)) {
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.getName().endsWith("pom.properties")) {
                    // Found it. Now load the properties.
                    try (InputStream is = jarFile.getInputStream(entry)) {
                        Properties props = new Properties();
                        props.load(is);
                        String groupId = props.getProperty("groupId");
                        if (groupId != null && !groupId.isBlank()) {
                            return groupId;
                        }
                    }
                }
            }
        } catch (Exception e) {
            throw new MemoizationAnalysisException("Error reading JAR file to find application package: " + jarPath, e);
        }

        throw new MemoizationAnalysisException(
                "Could not determine application package for JAR: " + jarPath
                        + ". No 'pom.properties' file with a 'groupId' found.");
    }


    /**
     * A method is memoizable if it has immutable parameters and immutable return
     * type.
     *
     * @param methodSignature The signature of the method to check.
     * @return true if the method is memoizable, false otherwise.
     */
    @Override
    public boolean isMemoizable(String methodSignature) {
        // A method is memoizable if it has immutable parameters and immutable return
        // type
        return hasImmutableParameters(methodSignature) && hasImmutableReturn(methodSignature);
    }

    public boolean readsMutableFields(SootMethod method) {
        // An abstract or native method doesn't have a body to analyze.
        if (!method.isConcrete() || !method.hasBody()) {
            return false;
        }

        Body body = method.getBody();

        // Iterate over each statement (Unit) in the method body.
        for (Stmt stmt : body.getStmts()) {
            // Each statement has "use boxes" that contain the values it reads.
            // For example, in "x = y.f;", the use box would contain "y.f".
            for (Value useValue : stmt.getUses().collect(Collectors.toList())) {
                // A FieldRef represents access to a static or instance field.
                // if (useValue instanceof JStaticFieldRef || useValue instanceof JInstanceFieldRef) {
                if (useValue instanceof JFieldRef) {
                    // We found a statement that reads a field.
                    FieldSignature fieldSignature = ((JFieldRef) useValue).getFieldSignature();
                    Optional<JavaSootField> optField = this.view.getField(fieldSignature);
                    if (optField.isPresent()) {
                        if (!optField.get().isFinal()) {
                            // Found a read of a mutable (non-final) field.
                            return true;
                        }
                    }
                }
            }
        }
        // If we finish the loop without finding any field reads, return false.
        return false;
    }

    @Override
    public boolean hasImmutableParameters(String methodSignature) {
        // Check if signature is valid first
        if (!SOOT_SIGNATURE_PATTERN.matcher(methodSignature).matches()) {
            return false;
        }

        String[] parameterTypes = extractParameterTypes(methodSignature);

        // If no parameters, return true (no mutable parameters to worry about)
        if (parameterTypes.length == 0) {
            return true;
        }

        // Check if all parameters are immutable
        for (String paramType : parameterTypes) {
            if (!isImmutableType(paramType.trim())) {
                return false;
            }
        }

        return true;
    }

    @Override
    public boolean hasImmutableReturn(String methodSignature) {
        // Check if signature is valid first
        if (!SOOT_SIGNATURE_PATTERN.matcher(methodSignature).matches()) {
            return false;
        }

        String returnType = extractReturnType(methodSignature);
        return isImmutableType(returnType);
    }

    /**
     * Extracts parameter types from a Soot signature.
     * 
     * @param signature Example: "<com.example.Class: int
     *                  method(java.lang.String,int)>"
     * @return Array of parameter type strings
     */
    private String[] extractParameterTypes(String signature) {
        Matcher matcher = SOOT_SIGNATURE_PATTERN.matcher(signature);
        if (!matcher.matches()) {
            logger.warn("Could not parse Soot signature: {}", signature);
            return new String[0];
        }

        String paramsStr = matcher.group(4); // The parameter list part
        if (paramsStr.isEmpty()) {
            return new String[0];
        }

        return paramsStr.split(",");
    }

    /**
     * Extracts the return type from a Soot signature.
     * 
     * @param signature Example: "<com.example.Class: int
     *                  method(java.lang.String,int)>"
     * @return The return type string
     */
    private String extractReturnType(String signature) {
        Matcher matcher = SOOT_SIGNATURE_PATTERN.matcher(signature);
        if (!matcher.matches()) {
            logger.warn("Could not parse Soot signature: {}", signature);
            return "";
        }

        return matcher.group(2).trim(); // The return type part
    }

    /**
     * Checks if a given type is immutable.
     * 
     * @param type The type to check (e.g., "java.lang.String", "int", "int[]")
     * @return true if the type is immutable, false otherwise
     */
    private boolean isImmutableType(String type) {
        // Handle array types - arrays are always mutable containers
        if (type.endsWith("[]")) {
            return false;
        }

        // Handle generic types - extract the base type (e.g., "MyObj<String>" ->
        // "MyObj")
        int genericStart = type.indexOf('<');
        if (genericStart != -1) {
            type = type.substring(0, genericStart);
        }

        return IMMUTABLE_TYPES.contains(type);
    }
}

/**
 * TASKS:
 * [DONE] make the output a list of signatures - this is a placeholder anyways.
 * depending on the refactoring procedure, I can change this to either
 * MethodInfo or SootMethod later
 * [DONE] add in isMemoizable method
 * [DONE] write simple script to run -- test and fix
 * 
 * LATER:
 * [X] Add support for kotlin through bytecode, i guess
 * Extend hasImmutableParameters to include other immutable types defined in
 * Android and Java.
 * 
 * 
 * IN THE END:
 * add support for CLI
 */