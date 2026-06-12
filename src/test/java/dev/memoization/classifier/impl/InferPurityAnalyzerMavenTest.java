package dev.memoization.classifier.impl;

import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.ProjectType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.Set;

@DisabledOnOs(OS.WINDOWS) // Infer is not typically installed on Windows
public class InferPurityAnalyzerMavenTest {

    private InferPurityAnalyzer analyzer;
    private static final String PROJECT_PATH = "/Users/musanto/Documents/Karim_Research/Memoization/infer_testing/linked_list_demo";

    @BeforeEach
    void setUp() {
        analyzer = new InferPurityAnalyzer();
    }

    @Test
    void testGetImpureMethodsWithRealMavenProject() throws MemoizationAnalysisException {
        // When
        Set<String> impureMethods = analyzer.getImpureMethods(PROJECT_PATH, ProjectType.JAVA_MAVEN);

        // Then
        System.out.println("Found " + impureMethods.size() + " impure methods:");
        impureMethods.forEach(System.out::println);
    }
}
