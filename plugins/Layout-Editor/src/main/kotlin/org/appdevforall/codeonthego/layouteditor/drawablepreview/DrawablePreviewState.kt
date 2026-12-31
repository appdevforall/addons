package org.appdevforall.codeonthego.layouteditor.drawablepreview

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * [vectorXml] is the editor's text for a vector, so the preview shows unsaved edits; null for an image.
 * Identity equality is deliberate: asking again for the same file must still reach the tab.
 */
internal class PreviewRequest(
	val file: File,
	val vectorXml: String?,
)

internal object DrawablePreviewState {
	private val mutableRequest = MutableStateFlow<PreviewRequest?>(null)
	val request: StateFlow<PreviewRequest?> = mutableRequest.asStateFlow()

	fun show(request: PreviewRequest) {
		mutableRequest.value = request
	}

	fun clear() {
		mutableRequest.value = null
	}
}
