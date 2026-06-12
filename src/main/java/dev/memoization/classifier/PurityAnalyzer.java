package dev.memoization.classifier;

import java.util.Set;

/**
 * Defines the contract for a tool that can analyze a project and identify a set of impure methods.
 */
public interface PurityAnalyzer {

    /**
     * Analyzes the given project and returns a set of methods considered impure.
     *
     * @param projectPath The file system path to the project to analyze.
     * @return A Set of Soot signatures for the impure methods.
     * @throws MemoizationAnalysisException if the analysis fails.
     */
    Set<String> getImpureMethods(String projectPath, ProjectType projectType) throws MemoizationAnalysisException;

    /**
     * Analyzes the given project and returns a set of methods considered pure.
     *
     * @param projectPath The file system path to the project to analyze.
     * @return A Set of Soot signatures for the pure methods.
     * @throws MemoizationAnalysisException if the analysis fails.
     */
    Set<String> getPureMethods(String projectPath, ProjectType projectType) throws MemoizationAnalysisException;
}
