#!/bin/bash

# Test script for JavaMemoizationClassifier with InferPurityAnalyzer
# Usage: ./test_classifier.sh [project_path]

set -e  # Exit on any error

# Default project path if none provided
DEFAULT_PROJECT="/Users/musanto/Documents/Karim_Research/Memoization/infer_testing/linked_list_demo_kotlin_gradle"
PROJECT_PATH="${1:-$DEFAULT_PROJECT}"
JAR_PATH="/Users/musanto/Documents/Karim_Research/Memoization/infer_testing/linked_list_demo_kotlin_gradle/build/libs/linkedlist-app-kotlin-1.0.0.jar"

echo "Testing JavaMemoizationClassifier with project: $PROJECT_PATH"
echo

# Check if project directory exists
if [ ! -d "$PROJECT_PATH" ]; then
    echo "Error: Project directory does not exist: $PROJECT_PATH"
    echo "Please provide a valid Java project path as an argument."
    echo "Usage: $0 <project_path>"
    exit 1
fi

# Ensure we're in the correct directory
SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
cd "$SCRIPT_DIR"

echo "Building the classification tool..."
mvn compile -q

echo "Running the test..."
echo

# Run the test with the specified project path
mvn -Djava_runtime_dir="/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home" exec:java -Dexec.mainClass="dev.memoization.MavenRunner" -Dexec.args="$PROJECT_PATH $JAR_PATH" -q

echo
echo "Test completed!"
