package app.ttriage.util

import androidx.core.text.HtmlCompat

object Html {
    /**
     * Converts an HTML fragment into readable plain text: tags removed, entities decoded,
     * whitespace collapsed, paragraphs separated by blank lines.
     */
    fun toPlainText(html: String?): String {
        if (html.isNullOrBlank()) return ""
        // Replace block-level boundaries with newlines so paragraphs survive the conversion.
        val prepared = html
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|li|h[1-6]|blockquote|tr|pre)>"), "\n\n")
            .replace(Regex("(?i)<img[^>]*>"), "")
            .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), "")
        val text = HtmlCompat.fromHtml(prepared, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
        return text
            .replace(' ', ' ')
            .replace("￼", "") // object replacement chars left over from images
            .lines()
            .map { it.trim() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }
}
