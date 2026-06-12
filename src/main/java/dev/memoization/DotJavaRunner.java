package dev.memoization;

import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.ProjectType;
import dev.memoization.classifier.MemoizationClassifier.FinalResult;
import dev.memoization.classifier.impl.InferPurityAnalyzer;
import dev.memoization.classifier.impl.JavaMemoizationClassifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;

/**
 * Test runner for the JavaMemoizationClassifier with InferPurityAnalyzer
 */
public class DotJavaRunner {
    
    private static final Logger logger = LoggerFactory.getLogger(DotJavaRunner.class);
    
    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: java dev.memoization.TestRunner <project_path>");
            System.err.println("Example: java dev.memoization.TestRunner /Users/musanto/Documents/Karim_Research/Memoization/infer_testing/linked_list_demo");
            System.exit(1);
        }
        
        String projectPath = args[0];
        String dotJava = args[1];

        System.out.println("=".repeat(80));
        System.out.println("Testing Memoization Classifier on Project: " + projectPath);
        System.out.println("=".repeat(80));
        
        try {
            // Step 1: Initialize the InferPurityAnalyzer
            System.out.println("\n1. Initializing InferPurityAnalyzer...");
            InferPurityAnalyzer purityAnalyzer = new InferPurityAnalyzer();
            
            // Step 2: Test purity analysis first
            System.out.println("\n2. Running purity analysis with Infer...");
            Set<String> impureMethods = purityAnalyzer.getImpureMethods(projectPath, ProjectType.STANDALONE_JAVA);
            
            System.out.println("Found " + impureMethods.size() + " impure methods:");
            if (impureMethods.isEmpty()) {
                System.out.println("  (No impure methods detected)");
            } else {
                int count = 1;
                for (String method : impureMethods) {
                    System.out.println("  " + count++ + ". " + method);
                }
            }
            
            // Step 3: Initialize the JavaMemoizationClassifier
            System.out.println("\n3. Initializing JavaMemoizationClassifier...");
            JavaMemoizationClassifier classifier = new JavaMemoizationClassifier(purityAnalyzer);
            
            // Step 4: Find memoizable methods
            System.out.println("\n4. Finding memoizable methods...");
            List<String> memoizableMethods = classifier.findMemoizableMethods(projectPath, dotJava, ProjectType.STANDALONE_JAVA).pureMethods();
            
            System.out.println("\nFound " + memoizableMethods.size() + " memoizable methods:");
            if (memoizableMethods.isEmpty()) {
                System.out.println("  (No memoizable methods found)");
            } else {
                int count = 1;
                for (String method : memoizableMethods) {
                    System.out.println("  " + count++ + ". " + method);
                    
                    // Show why this method is memoizable
                    boolean hasImmutableParams = classifier.hasImmutableParameters(method);
                    boolean hasImmutableReturn = classifier.hasImmutableReturn(method);
                    System.out.println(" -- Immutable parameters: " + hasImmutableParams);
                    System.out.println(" -- Immutable return type: " + hasImmutableReturn);
                }
            }
            
            // Step 5: Summary
            System.out.println("\n" + "=".repeat(80));
            System.out.println("SUMMARY:");
            System.out.println(" - Total impure methods: " + impureMethods.size());
            System.out.println(" - Total memoizable methods: " + memoizableMethods.size());
            System.out.println("=".repeat(80));
            
        } catch (MemoizationAnalysisException e) {
            logger.error("Analysis failed", e);
            System.err.println("Error during analysis: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        } catch (Exception e) {
            logger.error("Unexpected error", e);
            System.err.println("Unexpected error: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }
}
