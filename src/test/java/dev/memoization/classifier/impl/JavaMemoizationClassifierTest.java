package dev.memoization.classifier.impl;

import dev.memoization.classifier.MemoizationAnalysisException;
import dev.memoization.classifier.PurityAnalyzer;
import dev.memoization.classifier.ProjectType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JavaMemoizationClassifierTest {

    @Mock
    private PurityAnalyzer mockPurityAnalyzer;

    private JavaMemoizationClassifier classifier;

    @BeforeEach
    void setUp() {
        classifier = new JavaMemoizationClassifier(mockPurityAnalyzer);
    }

    @Test
    void testHasImmutableParameters_WithPrimitives() {
        // Test with primitive parameters
        String signature = "<com.example.Calculator: int add(int,double)>";
        assertTrue(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithString() {
        // Test with String parameter (immutable)
        String signature = "<com.example.Utils: int length(java.lang.String)>";
        assertTrue(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithMixedImmutableTypes() {
        // Test with mixed immutable types
        String signature = "<com.example.Service: java.lang.String format(java.lang.String,int,java.math.BigDecimal)>";
        assertTrue(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithNoParameters() {
        // Test with no parameters
        String signature = "<com.example.Utils: int getCurrentTime()>";
        assertTrue(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithMutableParameter() {
        // Test with mutable parameter (List)
        String signature = "<com.example.Service: void process(java.util.List)>";
        assertFalse(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithArrayParameter() {
        // Test with array parameter (arrays are mutable containers)
        String signature = "<com.example.Utils: int sum(int[])>";
        assertFalse(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableParameters_WithGenericParameter() {
        // Test with generic parameter
        String signature = "<com.example.Service: void process(java.util.List<java.lang.String>)>";
        assertFalse(classifier.hasImmutableParameters(signature));
    }

    @Test
    void testHasImmutableReturn_WithPrimitive() {
        // Test with primitive return type
        String signature = "<com.example.Calculator: int add(int,int)>";
        assertTrue(classifier.hasImmutableReturn(signature));
    }

    @Test
    void testHasImmutableReturn_WithString() {
        // Test with String return type
        String signature = "<com.example.Utils: java.lang.String getName()>";
        assertTrue(classifier.hasImmutableReturn(signature));
    }

    @Test
    void testHasImmutableReturn_WithVoid() {
        // Test with void return type
        String signature = "<com.example.Service: void process()>";
        assertFalse(classifier.hasImmutableReturn(signature));
    }

    @Test
    void testHasImmutableReturn_WithMutableType() {
        // Test with mutable return type
        String signature = "<com.example.Factory: java.util.List create()>";
        assertFalse(classifier.hasImmutableReturn(signature));
    }

    @Test
    void testHasImmutableReturn_WithArray() {
        // Test with array return type
        String signature = "<com.example.Factory: int[] createArray()>";
        assertFalse(classifier.hasImmutableReturn(signature));
    }

    @Test
    void testIsMemoizable_WithFullyImmutableMethod() {
        // Test with method that has immutable parameters and return type
        String signature = "<com.example.Calculator: int add(int,int)>";
        assertTrue(classifier.isMemoizable(signature));
    }

    @Test
    void testIsMemoizable_WithMutableParameter() {
        // Test with method that has mutable parameter
        String signature = "<com.example.Service: int process(java.util.List)>";
        assertFalse(classifier.isMemoizable(signature));
    }

    @Test
    void testIsMemoizable_WithMutableReturnType() {
        // Test with method that has mutable return type
        String signature = "<com.example.Factory: java.util.List create(int)>";
        assertFalse(classifier.isMemoizable(signature));
    }

    @Test
    void testIsMemoizable_WithBothMutable() {
        // Test with method that has both mutable parameters and return type
        String signature = "<com.example.Service: java.util.List process(java.util.Map)>";
        assertFalse(classifier.isMemoizable(signature));
    }

    @Test
    void testIsMemoizable_WithComplexImmutableTypes() {
        // Test with complex but immutable types
        String signature = "<com.example.Service: java.math.BigDecimal calculate(java.lang.String,java.time.LocalDate,java.math.BigInteger)>";
        assertTrue(classifier.isMemoizable(signature));
    }

    @Test
    void testIsMemoizable_WithPrimitiveWrappers() {
        // Test with primitive wrapper types
        String signature = "<com.example.Service: java.lang.Integer add(java.lang.Integer,java.lang.Double)>";
        assertTrue(classifier.isMemoizable(signature));
    }

    @Test
    void testFindMemoizableMethods_MockSetup() throws MemoizationAnalysisException {
        // This test just verifies the mock setup works correctly
        Set<String> impureMethods = new HashSet<>();
        impureMethods.add("<com.example.Service: void impureMethod(int)>");
        
        when(mockPurityAnalyzer.getImpureMethods(anyString(), ProjectType.JAVA_MAVEN)).thenReturn(impureMethods);
        
        // Just verify the mock is set up correctly
        Set<String> result = mockPurityAnalyzer.getImpureMethods("any-path", ProjectType.JAVA_MAVEN);
        assertNotNull(result);
        assertEquals(1, result.size());
        assertTrue(result.contains("<com.example.Service: void impureMethod(int)>"));
        
        // Note: Full integration test with findMemoizableMethods would require 
        // actual Java source files and proper SootUp setup
    }

    @Test
    void testInvalidSignatureHandling() {
        // Test with malformed signature
        String invalidSignature = "invalid signature format";
        
        // Should handle gracefully and return false for safety
        assertFalse(classifier.hasImmutableParameters(invalidSignature));
        assertFalse(classifier.hasImmutableReturn(invalidSignature));
        assertFalse(classifier.isMemoizable(invalidSignature));
    }

    @Test
    void testEdgeCases_EmptyParameterList() {
        // Test with empty parameter list and immutable return type
        String signature = "<com.example.Utils: int random()>";
        assertTrue(classifier.hasImmutableParameters(signature));
        assertTrue(classifier.hasImmutableReturn(signature)); // int is immutable
        assertTrue(classifier.isMemoizable(signature)); // both parameters and return are immutable
    }

    @Test
    void testEdgeCases_SingleParameter() {
        // Test with single parameter
        String signature = "<com.example.Utils: java.lang.String toString(int)>";
        assertTrue(classifier.hasImmutableParameters(signature));
        assertTrue(classifier.hasImmutableReturn(signature));
        assertTrue(classifier.isMemoizable(signature));
    }

    @Test
    void testTimeTypes() {
        // Test with various java.time types (all should be immutable)
        String[] timeSignatures = {
            "<com.example.DateUtils: java.time.LocalDate tomorrow(java.time.LocalDate)>",
            "<com.example.DateUtils: java.time.LocalDateTime now(java.time.ZonedDateTime)>",
            "<com.example.DateUtils: java.time.Instant parse(java.time.LocalTime)>"
        };

        for (String signature : timeSignatures) {
            assertTrue(classifier.hasImmutableParameters(signature), 
                "Failed for signature: " + signature);
            assertTrue(classifier.hasImmutableReturn(signature), 
                "Failed for signature: " + signature);
            assertTrue(classifier.isMemoizable(signature), 
                "Failed for signature: " + signature);
        }
    }

    @Test
    void testMathTypes() {
        // Test with java.math types (should be immutable)
        String signature = "<com.example.MathUtils: java.math.BigDecimal multiply(java.math.BigDecimal,java.math.BigInteger)>";
        assertTrue(classifier.hasImmutableParameters(signature));
        assertTrue(classifier.hasImmutableReturn(signature));
        assertTrue(classifier.isMemoizable(signature));
    }

    @Test
    void testArraysOfImmutableTypes() {
        // Even arrays of immutable types should be considered mutable
        String signature = "<com.example.Utils: java.lang.String process(java.lang.String[])>";
        assertFalse(classifier.hasImmutableParameters(signature));
        assertFalse(classifier.isMemoizable(signature));
    }

    @Test
    void testGenericTypesWithImmutableTypeParameters() {
        // Generic types should be considered mutable regardless of type parameters
        String signature = "<com.example.Service: java.util.Optional<java.lang.String> find(java.util.List<java.lang.Integer>)>";
        assertFalse(classifier.hasImmutableParameters(signature));
        assertFalse(classifier.hasImmutableReturn(signature));
        assertFalse(classifier.isMemoizable(signature));
    }
}
