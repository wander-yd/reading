package com.chmouel.liseur.data.mobi

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Entities

/** Turns the loose HTML of a MOBI file into XHTML that a strict parser takes. */
internal object MobiMarkup {

    fun parse(html: String): Document = Jsoup.parse(xmlText(html)).apply {
        outputSettings()
            .syntax(Document.OutputSettings.Syntax.xml)
            .escapeMode(Entities.EscapeMode.xhtml)
            .charset(Charsets.UTF_8)
            .prettyPrint(false)
    }

    /** The inside of [element], without the names XML has no declaration for. */
    fun inner(element: Element): String {
        for (child in element.select("*").asReversed()) {
            if (child === element) continue
            if (!NAME.matches(child.tagName())) child.unwrap() else clean(child)
        }
        return xmlText(element.html())
    }

    fun clean(element: Element) {
        element.attributes().map { it.key }.filterNot(ATTRIBUTE::matches).forEach(element::removeAttr)
    }

    fun page(title: String, language: String, head: String, body: String, bodyAttributes: String = ""): String =
        "$XML_HEADER<!DOCTYPE html>\n<html xmlns=\"$XHTML\" xmlns:epub=\"$EPUB\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" " +
            "xml:lang=\"${escape(language)}\" lang=\"${escape(language)}\"><head><title>${escape(title)}</title>$head</head>" +
            "<body$bodyAttributes>$body</body></html>\n"

    private val NAME = Regex("[A-Za-z_][A-Za-z0-9_.-]*")
    private val ATTRIBUTE = Regex("((xlink|epub|xml):)?[A-Za-z_][A-Za-z0-9_.-]*")
}
