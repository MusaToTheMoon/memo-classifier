import os
import sys
import argparse
import google.generativeai as genai
from dotenv import load_dotenv
from pathlib import Path
import time
import shutil
import random
import re
from collections import defaultdict
import logging

# --- Configuration ---
load_dotenv()
MAX_RETRIES = 3
RETRY_DELAY_SECONDS = 60

# --- System Prompt for the LLM ---
# This prompt is engineered to give the LLM a clear, structured task.
# SYSTEM_PROMPT = """
# You are an expert programmer specializing in automated code refactoring for performance optimization. Your task is to apply the "Wrapper Method" memoization pattern to a specific list of methods within a given source file.

# Use caffeine cache for memoization. Example:
#     Cache<List<Object>, Value> cache = Caffeine.newBuilder()
#         .maximumSize(10_000)
#         .expireAfterAccess(5, TimeUnit.MINUTES)
#         .build();

# Hashmap length:
#     Determine a suitable length for the hashmap based on the expected number of unique input combinations for the method parameters. Default to 10_000 if unclear. Also set expireAfterAccess(_, TimeUnit.MINUTES) to a suitable time. Default to 10 minutes if unclear.

# **INSTRUCTIONS:**
# 1.  You will receive the full content of a source file and a LIST of pure, computationally expensive method signatures to memoize.
# 2.  For EACH method in the list, you MUST apply the "Wrapper Method" memoization pattern precisely as follows:
#     a. Each method gets its own cache field.
#        - For Java, the field type must be Cache<List<Object>, ReturnType> for methods with parameters.
#        - For Kotlin, the field type must be Cache<MethodNameKey, ReturnType> for methods with parameters.
#     b. If the method has one or more parameters, create a `private data class` (Kotlin) eg, data class Key(val a: String, val b: Int, val c: Double) or for Java, build the key inside the wrapper with List.of(param1, param2, ...) in the exact parameter order. Name it based on the method, e.g., `MethodNameKey`. Use the memoizable method's return type as the value datatype.
#     c. Rename the original method by adding a "Logic" suffix (e.g., `myMethod` becomes `myMethodLogic`) and change its visibility to `private`.
#     d. Re-create the original public method. This new method is the memoization wrapper. It must not contain the original logic.
# 3.  Apply the refactoring for ALL provided methods in a single pass.
# 4.  Ensure all necessary imports are added. Add them only once at the top of the file.
# 5.  Do not change any other methods, fields, or logic in the file. Preserve all existing code and comments perfectly.
# 6.  Your final output MUST be ONLY the complete, refactored code for the entire source file. Do not include any explanations, apologies, or markdown formatting.

# Also add the following imports at the top only once, if missing.
#     For Java:
#         import com.github.benmanes.caffeine.cache.Cache;
#         import com.github.benmanes.caffeine.cache.Caffeine;
#         import java.util.List;
#         import java.util.concurrent.TimeUnit;
#     For Kotlin:
#         import com.github.benmanes.caffeine.cache.Cache
#         import com.github.benmanes.caffeine.cache.Caffeine
#         import java.util.concurrent.TimeUnit
# """

SYSTEM_PROMPT = """
You are an expert programmer specializing in automated code refactoring for performance optimization. Your task is to apply the "Wrapper Method" memoization pattern to a specific list of methods within a given source file.

Use LruCache for memoization. Example:
    LruCache<List<Object>, Value> cache = new LruCache<>(10_000);

Hashmap length:
    Determine a suitable length for the hashmap based on the expected number of unique input combinations for the method parameters. Default to 10_000 if unclear.

**INSTRUCTIONS:**
1.  You will receive the full content of a source file and a LIST of pure, computationally expensive method signatures to memoize.
2.  For EACH method in the list, you MUST apply the "Wrapper Method" memoization pattern precisely as follows:
    a. Each method gets its own cache field.
       - For Java, the field type must be List<Object> for methods with parameters.
       - For Kotlin, the field type must be MethodNameKey for methods with parameters.
    b. If the method has one or more parameters, create a `private data class` (Kotlin) eg, data class Key(val a: String, val b: Int, val c: Double) or for Java, build the key inside the wrapper with List.of(param1, param2, ...) in the exact parameter order. Name it based on the method, e.g., `MethodNameKey`. Use the memoizable method's return type as the value datatype.
    c. Rename the original method by adding a "Logic" suffix (e.g., `myMethod` becomes `myMethodLogic`) and change its visibility to `private`.
    d. Re-create the original public method. This new method is the memoization wrapper. It must not contain the original logic.
3.  Apply the refactoring for ALL provided methods in a single pass.
4.  Ensure all necessary imports are added. Add them only once at the top of the file.
5.  Do not change any other methods, fields, or logic in the file. Preserve all existing code and comments perfectly.
6.  Your final output MUST be ONLY the complete, refactored code for the entire source file. Do not include any explanations, apologies, or markdown formatting.

Also add the following imports at the top only once, if missing.
    For Java:
        import android.util.LruCache;
        import java.util.List;
    For Kotlin:
        import android.util.LruCache
"""


def build_user_prompt(source_code, method_signatures, language="java"):
    """Builds the user prompt with the file content and the list of target methods."""
    # Format the list of methods for clear presentation in the prompt
    formatted_methods = "\n".join([f"- `{sig}`" for sig in method_signatures])

    return f"""
**FILE CONTENT:**
```{language}
{source_code}
```

**METHODS TO MEMOIZE:**
{formatted_methods}

**REFACTORED FILE CONTENT:**
"""

def setup_gemini_model(api_key, model_name):
    """Configures and returns a Gemini model instance."""
    try:
        genai.configure(api_key=api_key)
        model = genai.GenerativeModel(
            model_name=model_name,
            system_instruction=SYSTEM_PROMPT
        )
        logging.info(f"Successfully configured Gemini model: {model_name}")
        return model
    except Exception as e:
        logging.error(f"Could not configure Gemini model. {e}")
        sys.exit(1)

def find_source_file_path(project_path, method_signature):
    """
    Parses a Soot method signature to find the corresponding .java or .kt file.
    This function is designed to be flexible for different project structures,
    including standard Java/Kotlin projects and multi-module Android projects.
    Example: '<com.example.MyClass: void myMethod()>' -> /path/to/project/app/src/main/java/com/example/MyClass.java
    """
    try:
        match = re.search(r"<([a-zA-Z0-9_.]+)", method_signature)
        if not match:
            logging.error(f"Could not parse class name from signature '{method_signature}'")
            return None

        class_name = match.group(1)
        # Handle inner classes by taking the outer class name
        if '$' in class_name:
            class_name = class_name.split('$')[0]

        relative_path_base = class_name.replace('.', '/')
        
        # Search for the Java or Kotlin file within the entire project directory
        for ext in [".java", ".kt"]:
            search_pattern = f"**/{relative_path_base}{ext}"
            found_files = list(project_path.glob(search_pattern))
            if found_files:
                # Return the first match found. This assumes no duplicate class names in the project.
                logging.debug(f"Found source file for '{class_name}': {found_files[0]}")
                return found_files[0]

        logging.warning(f"Could not find source file for class '{class_name}' in project '{project_path}'")
        return None
    except Exception as e:
        logging.error(f"Error parsing method signature '{method_signature}': {e}")
        return None

def refactor_with_gemini(model, file_content, method_signatures, language, retry_count=0):
    """
    Sends the refactoring request to the Gemini API with error handling and retries.
    """
    if retry_count >= MAX_RETRIES:
        logging.error(f"Max retries ({MAX_RETRIES}) reached. Skipping file.")
        return None

    user_prompt = build_user_prompt(file_content, method_signatures, language)
    
    try:
        logging.info(f"Sending request to Gemini API for {len(method_signatures)} method(s)...")
        response = model.generate_content(
            user_prompt,
            generation_config=genai.types.GenerationConfig(
                temperature=0.1,  # Lower temperature for more deterministic output
            ),
            request_options={'timeout': 300}
        )
        # Clean up the response from the LLM
        refactored_code = response.text.strip()
        if refactored_code.startswith("```java"):
            refactored_code = refactored_code[7:]
        if refactored_code.startswith("```kotlin"):
            refactored_code = refactored_code[10:]
        if refactored_code.endswith("```"):
            refactored_code = refactored_code[:-3]
        
        logging.info("Successfully received refactored code from LLM.")
        return refactored_code

    except Exception as e:
        logging.error(f"An error occurred during the Gemini API call: {e}")
        # Implement a retry mechanism for rate limiting errors
        if "rate limit" in str(e).lower():
            logging.warning(f"Rate limit likely exceeded. Retrying in {RETRY_DELAY_SECONDS} seconds... (Attempt {retry_count + 1}/{MAX_RETRIES})")
            time.sleep(RETRY_DELAY_SECONDS)
            return refactor_with_gemini(model, file_content, method_signatures, language, retry_count + 1)
        else:
            logging.error("An unexpected error occurred. Skipping this file.")
            return None

def list_gemini_models():
    """Lists available Gemini models."""
    # This function is for utility purposes to check available models.
    # It requires the GEMINI_API_KEY to be set in the environment.
    api_key = os.getenv("GEMINI_API_KEY")
    if not api_key:
        print("Error: GEMINI_API_KEY environment variable not found.", file=sys.stderr)
        sys.exit(1)
    
    genai.configure(api_key=api_key)

    print("List of models that support 'generateContent':\n")
    for m in genai.list_models():
        if 'generateContent' in m.supported_generation_methods:
            print(m.name)

    print("\nList of models that support 'embedContent':\n")
    for m in genai.list_models():
        if 'embedContent' in m.supported_generation_methods:
            print(m.name)

def ensure_caffeine_dependency_for_source_file(source_file: Path,
                                               project_root: Path,
                                               caffeine_coord: str = "com.github.ben-manes.caffeine:caffeine:2.9.3") -> None:
    """
    Given a source file and the project_root (project_to_modify),
    walk upward until project_root to find the nearest build.gradle or
    build.gradle.kts and add Caffeine dependency if missing.
    """
    source_path = Path(source_file).resolve()
    project_root = Path(project_root).resolve()

    if not source_path.exists():
        logging.error(f"Source file does not exist: {source_path}")
        return

    if not project_root.exists():
        logging.error(f"Project root does not exist: {project_root}")
        return

    # Start from the folder containing the source file
    cur = source_path if source_path.is_dir() else source_path.parent

    gradle_file = None

    while True:
        build_kts = cur / "build.gradle.kts"
        build_groovy = cur / "build.gradle"

        if build_kts.exists():
            gradle_file = build_kts
            break
        if build_groovy.exists():
            gradle_file = build_groovy
            break

        # Stop if we reached the project root dir
        if cur == project_root:
            break

        cur = cur.parent

    if gradle_file is None:
        logging.warning(f"No build.gradle or build.gradle.kts found above {source_path} within {project_root}")
        return

    logging.info(f"Found Gradle build file: {gradle_file}")

    # Read and modify the Gradle file
    try:
        content = gradle_file.read_text(encoding="utf8")
    except UnicodeDecodeError:
        logging.error(f"Skipping non text build file: {gradle_file}")
        return

    if caffeine_coord in content:
        logging.info(f"Skipping {gradle_file}, Caffeine dependency already present")
        return

    # Choose quoting style based on extension
    if gradle_file.suffix == ".kts":
        dep_line = f'    implementation("{caffeine_coord}")\n'
    else:
        dep_line = f"    implementation \'{caffeine_coord}\'\n"

    marker = "dependencies {"
    idx = content.find(marker)
    if idx == -1:
        logging.warning(f"No dependencies block found in {gradle_file}, not modifying")
        return

    insert_pos = idx + len(marker)
    new_content = content[:insert_pos] + "\n" + dep_line + content[insert_pos:]

    try:
        gradle_file.write_text(new_content, encoding="utf8")
        logging.info(f"Added Caffeine dependency to {gradle_file}")
    except Exception as e:
        logging.error(f"Failed to write updated Gradle file {gradle_file}: {e}")

def main():
    """Main function to drive the refactoring process."""
    parser = argparse.ArgumentParser(
        description="Automate Java method memoization using an LLM.",
        formatter_class=argparse.RawTextHelpFormatter
    )
    parser.add_argument(
        "--project-path",
        type=Path,
        required=True,
        help="The absolute path to the root of the Java project to be refactored."
    )
    parser.add_argument(
        "--methods-file",
        type=Path,
        required=True,
        help="Path to a text file containing the list of fully qualified method signatures to memoize (one per line)."
    )
    parser.add_argument(
        "--model-name",
        default="gemini-2.0-flash",
        help="The Gemini model to use for refactoring (default: gemini-2.0-flash)."
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        choices=["DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL"],
        help="Set the logging level (default: INFO)."
    )
    args = parser.parse_args()

    # --- 1. Initialization and Validation ---
    logging.basicConfig(
        level=args.log_level.upper(),
        format='%(levelname)s: %(message)s',
        stream=sys.stdout
    )

    api_key = os.getenv("GEMINI_API_KEY")
    if not api_key:
        logging.critical("GEMINI_API_KEY environment variable not found.")
        sys.exit(1)

    if not args.project_path.is_dir():
        logging.critical(f"Project path '{args.project_path}' is not a valid directory.")
        sys.exit(1)

    if not args.methods_file.is_file():
        logging.critical(f"Methods file '{args.methods_file}' not found.")
        sys.exit(1)

    # --- 2. Create a safe, writable copy of the project ---
    try:
        original_path = args.project_path.resolve()
        random_suffix = random.randint(10000, 99999)
        refactored_path = original_path.parent / f"{original_path.name}_{random_suffix}"

        logging.info(f"Creating a safe copy of the project at: {refactored_path}")

        # Copy the entire project directory to the new unique path
        shutil.copytree(original_path, refactored_path)
        
        # IMPORTANT: All subsequent operations will use the new path
        project_to_modify = refactored_path
        logging.info("Project copied successfully.")

    except Exception as e:
        logging.critical(f"Could not create a copy of the project. {e}")
        sys.exit(1)

    model = setup_gemini_model(api_key, args.model_name)
    
    with open(args.methods_file, 'r') as f:
        methods_to_refactor = [line.strip() for line in f if line.strip()]

    logging.info(f"Found {len(methods_to_refactor)} methods to refactor in '{args.methods_file.name}'.")
    
    # --- 3. Grouping Phase ---
    logging.info("Grouping methods by source file...")
    methods_by_file = defaultdict(list)
    for method_sig in methods_to_refactor:
        source_file = find_source_file_path(project_to_modify, method_sig)
        if source_file:
            methods_by_file[source_file].append(method_sig)
        else:
            logging.warning(f"Skipping method '{method_sig}' as its file could not be found.")

    logging.info(f"Found {len(methods_by_file)} unique files to refactor.")

    # --- 4. Refactoring Loop (now iterates over files) ---
    total_files = len(methods_by_file)
    for i, (source_file_path, method_sigs_for_file) in enumerate(methods_by_file.items()):
        logging.info("="*80)
        logging.info(f"Processing file {i + 1}/{total_files}: {source_file_path.name}")
        logging.info(f"Contains {len(method_sigs_for_file)} method(s) to refactor.")
        
        try:
            with open(source_file_path, 'r', encoding='utf-8') as f:
                original_code = f.read()
            
            # Determine the language from the file extension
            file_ext = source_file_path.suffix
            language = "kotlin" if file_ext == ".kt" else "java"
            logging.info(f"Detected language: {language}")

        except Exception as e:
            logging.error(f"Could not read file {source_file_path}. {e}")
            continue

        # Get the refactored code from the LLM for all methods in this file
        refactored_code = refactor_with_gemini(model, original_code, method_sigs_for_file, language)

        if refactored_code:
            try:
                with open(source_file_path, 'w', encoding='utf-8') as f:
                    f.write(refactored_code)

                # # add caffeine dependency if not present
                # ensure_caffeine_dependency_for_source_file(source_file_path, project_to_modify)

                logging.info(f"SUCCESS: Refactored code has been written to {source_file_path.name}")
            except Exception as e:
                logging.error(f"Failed to write changes to {source_file_path}. {e}")
        else:
            logging.warning(f"FAILURE: Refactored code is empty. No changes made to {source_file_path.name}")

    logging.info("="*80)
    logging.info("Refactoring process complete.")

if __name__ == "__main__":
    main()
