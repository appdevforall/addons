package dev.omar.plugin.iconsrepo.data.validation;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class IconNameRule implements ValidationRule {

    /*
     * Regex rules:
     * ^[a-z]          -> must start with a lowercase letter
     * (?!.*__)        -> must NOT contain double underscore
     * [a-z0-9_]*      -> allowed characters
     * (?<!_)$         -> must NOT end with underscore
     */
    private static final String PATTERN = "^[a-z](?!.*__)[a-z0-9_]*(?<!_)$";

    // Every Java keyword and literal: R.drawable.<name> must compile, so aapt rejects these.
    private static final Set<String> RESERVED_KEYWORDS = new HashSet<>(Arrays.asList(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "import", "instanceof", "int", "interface", "long", "native", "new", "package",
            "private", "protected", "public", "return", "short", "static", "strictfp",
            "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try",
            "void", "volatile", "while", "true", "false", "null"
    ));

    @Override
    public boolean isValid(String input) {
        if (input == null) return false;

        input = input.trim();

        // Length check (optional but practical)
        if (input.isEmpty() || input.length() > 100) return false;

        // Pattern check
        if (!input.matches(PATTERN)) return false;

        // Reserved keywords check
        if (RESERVED_KEYWORDS.contains(input)) return false;

        return true;
    }

    @Override
    public String getErrorMessage() {
        return "Invalid name. Use lowercase letters, digits, or underscore. " +
               "Must start with a letter, cannot end with '_', contain '__', or be a reserved keyword.";
    }
}