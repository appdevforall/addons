package org.appdevforall.codeonthego.layouteditor

import android.view.View
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.plugins.services.IdeTooltipService

object LayoutEditorDocs {

    const val CATEGORY = "plugin_org.appdevforall.codeonthego.layouteditor"
    private const val IDE_CATEGORY_JAVA = "java"
    private const val IDE_CATEGORY_XML = "xml"
    private const val PALETTE_DESIGN_PACKAGE = "org.appdevforall.codeonthego.layouteditor.editor.palette."

    const val TAG_OVERVIEW = "layouteditor.overview"
    const val TAG_HELP = "layouteditor.help"
    const val TAG_VIEW_TYPE = "layouteditor.view_type"
    const val TAG_DEVICE_SIZE = "layouteditor.device_size"
    const val TAG_PALETTE = "layouteditor.palette"
    const val TAG_STRUCTURE = "layouteditor.structure"
    const val TAG_WIDGET = "layouteditor.widget"
    const val TAG_ATTRIBUTE = "layouteditor.attribute"
    const val TAG_ADD_ATTRIBUTE = "layouteditor.add_attribute"
    const val TAG_REMOVE_ATTRIBUTE = "layouteditor.remove_attribute"

    private fun service(): IdeTooltipService? =
        PluginFragmentHelper.getServiceRegistry(LayoutEditorPlugin.PLUGIN_ID)
            ?.get(IdeTooltipService::class.java)

    fun show(anchor: View, tag: String) {
        service()?.showTooltip(anchor, tag)
    }

    fun showWidget(anchor: View, widgetClass: Class<*>) {
        val documented = if (widgetClass.name.startsWith(PALETTE_DESIGN_PACKAGE)) widgetClass.superclass else widgetClass
        service()?.showTooltip(anchor, IDE_CATEGORY_JAVA, documented.name)
    }

    fun showAttribute(anchor: View, attributeName: String) {
        service()?.showTooltip(anchor, IDE_CATEGORY_XML, attributeName.substringAfterLast(":"))
    }

    fun bindLongPress(view: View, tag: String) {
        view.setOnLongClickListener {
            show(it, tag)
            true
        }
    }
}
