package org.appdevforall.codeonthego.layouteditor.drawablepreview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DrawableFilesTest {
	private val vectorXml =
		"""
		<?xml version="1.0" encoding="utf-8"?>
		<!-- Launcher foreground -->
		<vector xmlns:android="http://schemas.android.com/apk/res/android"
		    android:width="24dp" android:height="24dp"
		    android:viewportWidth="24" android:viewportHeight="24">
		    <path android:fillColor="#FF000000" android:pathData="M12,2L2,22h20z"/>
		</vector>
		""".trimIndent()

	@Test
	fun givenImagesAndroidDecodes_whenAskedIfRaster_thenEveryOneIs() {
		listOf("logo.png", "LOGO.PNG", "photo.jpg", "photo.jpeg", "icon.webp", "spinner.gif", "old.bmp", "button.9.png")
			.forEach { name -> assertTrue(name, DrawableFiles.isRaster(File("/p/res/drawable/$name"))) }
	}

	@Test
	fun givenFilesThatAreNotImages_whenAskedIfRaster_thenNoneIs() {
		listOf("ic_add.xml", "logo.svg", "app.apk", "notes.txt", "png")
			.forEach { name -> assertFalse(name, DrawableFiles.isRaster(File("/p/res/drawable/$name"))) }
	}

	@Test
	fun givenXmlWhoseRootIsVector_whenAskedIfVector_thenItIs() {
		assertTrue(DrawableFiles.isVector(File("/p/res/drawable/ic_add.xml"), vectorXml))
	}

	@Test
	fun givenXmlWhoseRootIsVectorAndHasNoDeclaration_whenAskedIfVector_thenItIs() {
		assertTrue(DrawableFiles.isVector(File("/p/res/drawable/ic_add.xml"), "<vector/>"))
	}

	@Test
	fun givenOtherDrawableXml_whenAskedIfVector_thenNoneIs() {
		listOf(
			"<shape android:shape=\"oval\"/>",
			"<selector><item android:drawable=\"@drawable/a\"/></selector>",
			"<animated-vector android:drawable=\"@drawable/a\"/>",
			"<vector-like/>",
		).forEach { xml -> assertFalse(xml, DrawableFiles.isVector(File("/p/res/drawable/a.xml"), xml)) }
	}

	@Test
	fun givenACommentThatMentionsVectorBeforeAShapeRoot_whenAskedIfVector_thenItIsNot() {
		val xml = "<?xml version=\"1.0\"?>\n<!-- was a <vector> once -->\n<shape/>"

		assertFalse(DrawableFiles.isVector(File("/p/res/drawable/a.xml"), xml))
	}

	@Test
	fun givenVectorTextInAFileThatIsNotXml_whenAskedIfVector_thenItIsNot() {
		assertFalse(DrawableFiles.isVector(File("/p/notes/vector.txt"), vectorXml))
	}

	@Test
	fun givenNoTextOrAnUnfinishedComment_whenAskedIfVector_thenItIsNot() {
		val file = File("/p/res/drawable/a.xml")

		assertFalse(DrawableFiles.isVector(file, null))
		assertFalse(DrawableFiles.isVector(file, ""))
		assertFalse(DrawableFiles.isVector(file, "<!-- <vector/>"))
	}
}
