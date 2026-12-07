package eu.kanade.tachiyomi.extension.all.smblibrary

import eu.kanade.tachiyomi.source.model.SManga
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXNotRecognizedException
import org.xml.sax.SAXNotSupportedException
import org.xml.sax.SAXParseException
import org.xml.sax.XMLReader
import org.xml.sax.ext.DefaultHandler2
import java.io.InputStream
import javax.xml.XMLConstants
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

internal class ComicInfo private constructor(private val fields: Map<String, String>) {
    fun applyTo(manga: SManga) {
        fields["Series"]?.let { manga.title = it }
        fields["Writer"]?.let { manga.author = it }
        fields["Summary"]?.let { manga.description = it }
        joined(listOfNotNull(fields["Genre"], fields["Tags"], fields["Categories"]))?.let { manga.genre = it }
        joined(
            listOfNotNull(fields["Penciller"], fields["Inker"], fields["Colorist"], fields["Letterer"], fields["CoverArtist"])
                .flatMap { it.split(", ") },
        )?.let { manga.artist = it }
        when (fields["PublishingStatusTachiyomi"]) {
            "Ongoing" -> SManga.ONGOING
            "Completed" -> SManga.COMPLETED
            "Licensed" -> SManga.LICENSED
            "Publishing finished" -> SManga.PUBLISHING_FINISHED
            "Cancelled" -> SManga.CANCELLED
            "On hiatus" -> SManga.ON_HIATUS
            "Unknown" -> SManga.UNKNOWN
            else -> null
        }?.let { manga.status = it }
    }

    private fun joined(values: List<String>): String? = values.filter { it.isNotBlank() }
        .distinct()
        .joinToString { it.trim() }
        .takeIf { it.isNotEmpty() }

    companion object {
        fun read(
            input: InputStream,
            reader: XMLReader = createReader(),
        ): ComicInfo? {
            val handler = ComicInfoHandler()
            reader.contentHandler = handler
            reader.errorHandler = handler
            reader.entityResolver = handler
            configureIfSupported { reader.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            configureIfSupported { reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            configureIfSupported { reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            configureIfSupported { reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler) }
            return try {
                reader.parse(InputSource(input))
                ComicInfo(handler.fields)
            } catch (_: SAXException) {
                null
            }
        }

        private fun createReader(): XMLReader = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            configureIfSupported { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }.newSAXParser().xmlReader

        private inline fun configureIfSupported(configure: () -> Unit) {
            try {
                configure()
            } catch (_: SAXNotRecognizedException) {
            } catch (_: SAXNotSupportedException) {
            } catch (_: ParserConfigurationException) {
            }
        }
    }
}

private class ComicInfoHandler : DefaultHandler2() {
    val fields = mutableMapOf<String, String>()
    private var depth = 0
    private var field: String? = null
    private val text = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        depth++
        if (depth == 1 && (uri.isNotEmpty() || localName != "ComicInfo")) throw ForbiddenXml()
        if (depth == 2) {
            field = localName.takeIf {
                when (uri) {
                    "" -> it in STANDARD_FIELDS
                    "http://www.w3.org/2001/XMLSchema" -> it == "Categories" || it == "PublishingStatusTachiyomi"
                    else -> false
                }
            }
            text.clear()
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (field != null) text.append(ch, start, length)
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        if (depth == 2) {
            val name = field
            if (name != null && text.isNotBlank()) fields[name] = text.toString()
            field = null
        }
        depth--
    }

    override fun error(e: SAXParseException) = throw e

    override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw ForbiddenXml()

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw ForbiddenXml()

    override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource = throw ForbiddenXml()

    class ForbiddenXml : SAXException()

    companion object {
        private val STANDARD_FIELDS = setOf(
            "Series", "Writer", "Summary", "Penciller", "Inker", "Colorist", "Letterer", "CoverArtist", "Genre", "Tags",
        )
    }
}
