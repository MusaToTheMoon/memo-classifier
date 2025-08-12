package dev.memoization.classifier;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MethodInfo {
    private final String className;
    private final String methodName;
    private final String returnType;
    private final String[] parameterTypes;

    public MethodInfo(String className, String methodName, String returnType,
            String[] parameterTypes) {
        this.className = className;
        this.methodName = methodName;
        this.returnType = returnType;
        this.parameterTypes = parameterTypes;
    }

    public String getClassName() {
        return className;
    }

    public String getMethodName() {
        return methodName;
    }

    public String getReturnType() {
        return returnType;
    }

    public String[] getParameterTypes() {
        return parameterTypes;
    }

    public String toSootSignature() {
        return String.format("<%s: %s %s(%s)>",
                this.className,
                this.returnType,
                this.methodName,
                String.join(",", this.parameterTypes));
    }

    /**
     * A pattern to parse a SootUp method signature.
     * It captures: 1=ClassName, 2=ReturnType, 3=MethodName, 4=Parameters
     */
    private static final Pattern SOOT_SIGNATURE_PATTERN = Pattern.compile("<(.+): (.+) (.+)\\((.*)\\)>");

    public static MethodInfo fromSootSignature(String sootSignature) {
        Matcher matcher = SOOT_SIGNATURE_PATTERN.matcher(sootSignature);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid Soot signature format: " + sootSignature);
        }

        String className = matcher.group(1);
        String returnType = matcher.group(2);
        String methodName = matcher.group(3);
        String paramsStr = matcher.group(4);

        String[] parameterTypes = paramsStr.isEmpty() ? new String[0] : paramsStr.split(",");

        return new MethodInfo(className, methodName, returnType, parameterTypes);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (o == null || getClass() != o.getClass())
            return false;
        MethodInfo that = (MethodInfo) o;
        return Objects.equals(this.toSootSignature(), that.toSootSignature());
    }

    @Override
    public int hashCode() {
        return Objects.hash(toSootSignature());
    }
}