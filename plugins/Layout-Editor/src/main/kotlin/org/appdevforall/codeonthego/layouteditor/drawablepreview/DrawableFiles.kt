package org.appdevforall.codeonthego.layouteditor.drawablepreview

import java.io.File

internal object DrawableFiles {
	private val rasterExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

	fun isRaster(file: File): Boolean = file.extension.lowercase() in rasterExtensions

	fun isVector(file: File, text: String?): Boolean =
		file.extension.equals("xml", ignoreCase = true) && text != null && rootElementName(text) == "vector"

	private fun rootElementName(xml: String): String? {
		var start = 0
		while (true) {
			start = xml.indexOf('<', start)
			if (start < 0) return null
			start =
				when {
					xml.startsWith("<!--", start) -> xml.indexOf("-->", start + 4).takeIf { it >= 0 }?.plus(3)
					xml.startsWith("<?", start) || xml.startsWith("<!", start) ->
						xml.indexOf('>', start).takeIf { it >= 0 }?.plus(1)
					else -> return xml.substring(start + 1).takeWhile { !it.isWhitespace() && it != '>' && it != '/' }
				} ?: return null
		}
	}
}
