package org.appdevforall.codeonthego.plugins.aicore.viewmodel

private val TIME_LINE = Regex("\n\nCurrent date and time on the user's device: [^\n]+")

/** A sent message without the line stating the device's time, for a test about its other text. */
internal fun withoutTime(message: String): String = message.replace(TIME_LINE, "")
