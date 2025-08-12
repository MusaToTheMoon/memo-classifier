package dev.memoization.classifier;

import java.util.List;

public interface MemoizationClassifier {
    List<String> findMemoizableMethods(String projectPath, String jarPath) throws MemoizationAnalysisException;

    boolean isMemoizable(String methodSignature);
    boolean hasImmutableParameters(String methodSignature);
    boolean hasImmutableReturn(String methodSignature);
}