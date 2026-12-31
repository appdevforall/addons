package org.appdevforall.codeonthego.layouteditor.drawablepreview

import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.signature.ObjectKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.layouteditor.LayoutEditorPlugin
import org.appdevforall.codeonthego.layouteditor.R
import org.appdevforall.codeonthego.layouteditor.databinding.FragmentDrawablePreviewBinding
import org.appdevforall.codeonthego.layouteditor.views.AlphaPatternDrawable
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.vectormaster.VectorMasterDrawable
import java.io.File
import kotlin.math.roundToInt

/** The "Drawable Preview" editor tab: shows the image or vector last sent to [DrawablePreviewState]. */
class DrawablePreviewFragment : Fragment() {
	private var binding: FragmentDrawablePreviewBinding? = null

	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?,
	): View {
		val binding =
			FragmentDrawablePreviewBinding.inflate(
				PluginFragmentHelper.getPluginInflater(LayoutEditorPlugin.PLUGIN_ID, inflater),
				container,
				false,
			)
		this.binding = binding
		return binding.root
	}

	override fun onViewCreated(
		view: View,
		savedInstanceState: Bundle?,
	) {
		super.onViewCreated(view, savedInstanceState)
		checkNotNull(binding).checkerboard.setImageDrawable(
			AlphaPatternDrawable(CHECKER_SQUARE_PX, CHECKER_LIGHT_SQUARE, CHECKER_DARK_SQUARE),
		)
		viewLifecycleOwner.lifecycleScope.launch {
			viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
				DrawablePreviewState.request.filterNotNull().collect { show(it) }
			}
		}
	}

	override fun onDestroyView() {
		binding = null
		super.onDestroyView()
	}

	private suspend fun show(request: PreviewRequest) {
		val binding = binding ?: return
		binding.fileName.text = request.file.name
		binding.drawable.contentDescription = request.file.name
		val vectorXml = request.vectorXml
		if (vectorXml == null) {
			showImage(binding, request.file)
		} else {
			showVector(binding, vectorXml)
		}
	}

	private suspend fun showImage(
		binding: FragmentDrawablePreviewBinding,
		file: File,
	) {
		val (bounds, lastModified) =
			withContext(Dispatchers.IO) {
				val options =
					BitmapFactory.Options().apply {
						inJustDecodeBounds = true
						BitmapFactory.decodeFile(file.path, this)
					}
				options to file.lastModified()
			}
		if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
			showError(binding, R.string.drawable_preview_error_image)
			return
		}
		showDrawableArea(binding, R.string.drawable_preview_size_px, bounds.outWidth, bounds.outHeight)
		Glide
			.with(this)
			.load(file)
			.signature(ObjectKey(lastModified))
			.listener(ShowErrorOnFailure(binding))
			.into(binding.drawable)
	}

	private suspend fun showVector(
		binding: FragmentDrawablePreviewBinding,
		vectorXml: String,
	) {
		val context = binding.root.context
		// The parser only catches XML and IO errors; a bad number or a missing pathData escapes as a
		// RuntimeException, which here just means the vector can't be drawn.
		val vector =
			withContext(Dispatchers.Default) {
				try {
					VectorMasterDrawable(context).apply {
						setExactFillColors(true)
						setInputStream(vectorXml.byteInputStream())
					}
				} catch (_: RuntimeException) {
					null
				}
			}
		if (vector == null || !vector.isVector) {
			showError(binding, R.string.drawable_preview_error_vector)
			return
		}
		val density = context.resources.displayMetrics.density
		showDrawableArea(
			binding,
			R.string.drawable_preview_size_dp,
			(vector.intrinsicWidth / density).roundToInt(),
			(vector.intrinsicHeight / density).roundToInt(),
		)
		Glide.with(this).clear(binding.drawable)
		binding.drawable.setImageDrawable(vector)
		binding.drawable.reset()
	}

	private fun showDrawableArea(
		binding: FragmentDrawablePreviewBinding,
		@StringRes sizeFormat: Int,
		width: Int,
		height: Int,
	) {
		binding.size.text = binding.root.context.getString(sizeFormat, width, height)
		binding.error.visibility = View.GONE
		binding.checkerboard.visibility = View.VISIBLE
		binding.drawable.visibility = View.VISIBLE
	}

	private fun showError(
		binding: FragmentDrawablePreviewBinding,
		@StringRes message: Int,
	) {
		Glide.with(this).clear(binding.drawable)
		binding.size.text = null
		binding.error.setText(message)
		binding.error.visibility = View.VISIBLE
		binding.checkerboard.visibility = View.GONE
		binding.drawable.visibility = View.GONE
	}

	private inner class ShowErrorOnFailure(
		private val binding: FragmentDrawablePreviewBinding,
	) : RequestListener<Drawable> {
		override fun onLoadFailed(
			e: GlideException?,
			model: Any?,
			target: Target<Drawable>,
			isFirstResource: Boolean,
		): Boolean {
			showError(binding, R.string.drawable_preview_error_image)
			return true
		}

		override fun onResourceReady(
			resource: Drawable,
			model: Any,
			target: Target<Drawable>?,
			dataSource: DataSource,
			isFirstResource: Boolean,
		): Boolean = false
	}

	private companion object {
		// Matches the Resource Manager's full-screen drawable preview.
		const val CHECKER_SQUARE_PX = 24

		// Light, so black icons stay readable now that the preview draws exact colors.
		const val CHECKER_LIGHT_SQUARE = 0xFFE0E0E0.toInt()
		const val CHECKER_DARK_SQUARE = 0xFFBDBDBD.toInt()
	}
}
