# Memoization Classification Tool

A static analysis tool that identifies Java methods suitable for memoization using SootUp and Meta's Infer.

## Tasklist
1. Add a CLI for ease of use
2. Test gradle generated .jar 

## Overview

This tool implements a pipeline that:
1. Uses Meta's Infer to identify impure methods
2. Uses SootUp to extract all methods from Java projects
3. Calculates pure methods (all methods - impure methods)
4. Applies additional memoization-specific checks (immutable parameters, appropriate return types)
5. Outputs a list of methods that are safe to memoize

## Prerequisites

- Java 11 or higher
- Maven 3.6 or higher
- [Meta's Infer](https://fbinfer.com/) installed and accessible from command line

### Installing Infer

**From Source:**
See the [official Infer installation guide](https://fbinfer.com/docs/getting-started)

## Usage

```bash
# Clone the repository
git clone <repository-url>
cd clf_procedure

# Run one of the provided bash scripts, but first edit the DEFAULT_PROJECT and JAVA_PATH variables inside the scripts
bash test_dot_java_classifier.sh
bash test_maven_classifier.sh
```
Look inside the bash scripts for examples of usage.

## Analysis Pipeline

The tool follows this analysis pipeline:

1. **Method Extraction**: Uses SootUp to extract all methods from the Java project
2. **Impurity Detection**: Runs Infer with `--impurity` flag to identify methods with side effects
3. **Pure Method Calculation**: Computes pure methods as (all methods - impure methods)
4. **Memoization Filtering**: Applies additional checks:
   - Must have non-void return type
   - Must not be a constructor
   - Return type must be primitive or immutable
   - All parameters must be primitive or immutable

Currently supported immutable types:
- All primitive types (`int`, `long`, `double`, `float`, `boolean`, `char`, `byte`, `short`)
- `String`, `Integer`, `Long`, `Double`, `Float`, `Boolean`, `Character`, `Byte`, `Short`
- `BigInteger`, `BigDecimal`

## Project Structure

Structure follows a standard Maven project.

MemoizationClassifier interface is defined at src/main/java/dev/memoization/classifier/MemoizationClassifier.java

Implementation of the interface for Java is present inside the impl subfolder.

DotJavaRunner.java and MavenRunner.java are two Java files to run and test JavaMemoizationClassifer. These contain 'main' entry points that are invoked in the test_dot_java_classifier.sh and test_maven_classifier.sh.

## Troubleshooting

### "Infer not found" Error
Ensure Infer is installed and accessible:
```bash
infer --version
```

### SootUp Analysis Errors
Make sure your input can be compiled:

**For .java files:**
```bash
cd /path/to/your/project
javac -cp . YourFile.java
```

**For Maven projects (when analyzing .jar files):**
```bash
cd /path/to/your/project
mvn clean package
```

## Extending the Tool

### Adding New Immutable Types

Modify the `isReturnTypeMemoizable()` and `isParameterTypeMemoizable()` methods in `DefaultMemoizationClassifier`:

```java
Set<String> immutableTypes = Set.of(
    "java.lang.String",
    "java.lang.Integer",
    "your.custom.ImmutableClass"  // Add your types here
);
```

## License

MIT License

Copyright (c) 2025 Muhammad Musa Khan. Attribution required, no warranty provided.