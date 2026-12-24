package org.appdevforall.codeonthego.layouteditor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class LayoutEditorPluginTest {

    @Test
    fun `resolveResDirectory handles project name containing layout`() {
        val layoutFile = File("/storage/emulated/0/Projects/mylayoutdemo/app/src/main/res/layout/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertEquals(
            File("/storage/emulated/0/Projects/mylayoutdemo/app/src/main/res"),
            resDir,
        )
    }

    @Test
    fun `resolveResDirectory handles project named layouts`() {
        val layoutFile = File("/storage/emulated/0/Projects/layouts/app/src/main/res/layout/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertEquals(
            File("/storage/emulated/0/Projects/layouts/app/src/main/res"),
            resDir,
        )
    }

    @Test
    fun `resolveResDirectory handles control project without layout in path`() {
        val layoutFile = File("/storage/emulated/0/Projects/MyApp/app/src/main/res/layout/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertEquals(
            File("/storage/emulated/0/Projects/MyApp/app/src/main/res"),
            resDir,
        )
    }

    @Test
    fun `resolveResDirectory handles qualified layout folder`() {
        val layoutFile = File("/storage/emulated/0/Projects/mylayoutdemo/app/src/main/res/layout-land/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertEquals(
            File("/storage/emulated/0/Projects/mylayoutdemo/app/src/main/res"),
            resDir,
        )
    }

    @Test
    fun `resolveResDirectory handles multiple layout segments in ancestor path`() {
        val layoutFile = File("/storage/emulated/0/layout/mylayout/app/src/main/res/layout/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertEquals(
            File("/storage/emulated/0/layout/mylayout/app/src/main/res"),
            resDir,
        )
    }

    @Test
    fun `resolveResDirectory returns null for root-level file`() {
        val layoutFile = File("/activity_main.xml")

        val resDir = LayoutEditorPlugin.resolveResDirectory(layoutFile)

        assertNull(resDir)
    }
}
