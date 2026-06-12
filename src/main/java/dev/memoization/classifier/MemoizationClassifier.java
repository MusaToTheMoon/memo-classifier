package dev.memoization.classifier;

import java.util.List;

public interface MemoizationClassifier {
    public record FinalResult(List<String> pureMethods, List<String> possiblyPureMethods) {}
    
    FinalResult findMemoizableMethods(String projectPath, String jarPath, ProjectType projectType) throws MemoizationAnalysisException;

    boolean isMemoizable(String methodSignature);
    boolean hasImmutableParameters(String methodSignature);
    boolean hasImmutableReturn(String methodSignature);
}