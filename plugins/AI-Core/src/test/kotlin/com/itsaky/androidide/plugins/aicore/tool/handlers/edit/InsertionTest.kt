package com.itsaky.androidide.plugins.aicore.tool.handlers.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [Insertion]: code a model asks to add, without saying where, lands where it
 * compiles, and is expressed as an edit of text the file holds exactly once.
 */
class InsertionTest {

    private val javaClass = "package a;\n\npublic class Main {\n    void run() {\n    }\n}\n"

    private fun applied(original: String, addition: String): String {
        val placed = Insertion.place(original, addition)
        assertEquals("the replaced text must be in the file once", 1, original.split(placed.oldString).size - 1)
        return original.replace(placed.oldString, placed.newString)
    }

    @Test
    fun givenAJavaClass_whenAMethodIsAdded_thenItBecomesTheClassesLastMember() {
        val result = applied(javaClass, "public String greet() {\n    return \"Hello\";\n}\n")

        assertEquals(
            "package a;\n\npublic class Main {\n    void run() {\n    }\n\n" +
                "    public String greet() {\n        return \"Hello\";\n    }\n}\n",
            result,
        )
    }

    @Test
    fun givenAJavaClass_whenPlaced_thenTheResultSaysWhereTheCodeWent() {
        assertEquals("in class Main, before its closing brace", Insertion.place(javaClass, "int a;").where)
    }

    @Test
    fun givenAKotlinFileEndingInATopLevelFunction_whenAFunctionIsAdded_thenItGoesAfterThatFunction() {
        // Before that function's closing brace it would become a function local to it.
        val original = "class A {\n    val x = 1\n}\n\nfun helper() {\n    println()\n}\n"

        val result = applied(original, "fun other() = 2")

        assertEquals(original + "\nfun other() = 2\n", result)
    }

    @Test
    fun givenAResourceFile_whenAnElementIsAdded_thenItGoesInsideTheRootElement() {
        val original = "<?xml version=\"1.0\"?>\n<resources>\n    <string name=\"a\">A</string>\n</resources>\n"

        val result = applied(original, "<string name=\"b\">B</string>")

        assertEquals(
            "<?xml version=\"1.0\"?>\n<resources>\n    <string name=\"a\">A</string>\n    <string name=\"b\">B</string>\n</resources>\n",
            result,
        )
    }

    @Test
    fun givenAFileThatIsNeitherCodeNorXml_whenALineIsAdded_thenItGoesOnItsOwnLineAtTheEnd() {
        assertEquals("a=1\nb=2\nc=3\n", applied("a=1\nb=2", "c=3"))
    }

    @Test
    fun givenClosingLinesThatRepeatEarlierInTheFile_whenPlaced_thenTheReplacedTextStillOccursOnce() {
        val original = "class A {\n    class B {\n    }\n}\n\nclass C {\n    class D {\n    }\n}\n"

        val result = applied(original, "val x = 1")

        assertTrue(result, result.endsWith("    class D {\n    }\n\n    val x = 1\n}\n"))
    }

    @Test
    fun givenAnAdditionTheModelAlreadyIndented_whenPlaced_thenItsIndentationIsKept() {
        val result = applied(javaClass, "  int a;")

        assertTrue(result, result.contains("\n  int a;\n}"))
    }

    @Test
    fun givenAFileWithWindowsLineEndings_whenPlaced_thenTheAdditionUsesThemToo() {
        val result = applied(javaClass.replace("\n", "\r\n"), "int a;\nint b;")

        assertTrue(result, result.endsWith("    }\r\n\r\n    int a;\r\n    int b;\r\n}\r\n"))
    }

    @Test
    fun givenAnEmptyClassBody_whenAMemberIsAdded_thenNoBlankLineIsPutBeforeIt() {
        assertEquals("class A {\n    int a;\n}\n", applied("class A {\n}\n", "int a;"))
    }
}
