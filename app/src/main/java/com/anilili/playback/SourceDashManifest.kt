package com.anilili.playback

import com.anilili.data.extensions.SourceVideoResource
import com.anilili.data.extensions.requireSourceUrl
import java.io.StringReader
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xmlpull.v1.XmlPullParser

/** Rewrites only public media references. DRM needs a separate typed native owner, never an XML flag. */
internal fun rewriteSourceDashManifest(xml: String, documentUrl: String, references: SourceDashReferences, protected: Boolean = false): String =
    references.transaction { rewriteDashManifest(xml, documentUrl, it, protected) }

private fun rewriteDashManifest(xml: String, documentUrl: String, references: SourceDashReferences, protected: Boolean): String {
    require(xml.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024 && xml.none { it < ' ' && it !in "\t\r\n" })
    require(!Regex("<!DOCTYPE|<!ENTITY", RegexOption.IGNORE_CASE).containsMatchIn(xml)) { "DASH external declarations are not permitted" }
    // Stop hostile nesting/comment floods before a DOM can allocate the entire input tree.
    val preflight = android.util.Xml.newPullParser().apply { setInput(StringReader(xml)) }
    var tokens = 0
    while (preflight.eventType != XmlPullParser.END_DOCUMENT) {
        require(++tokens <= 50000 && preflight.depth <= 64) { "DASH XML shape limit" }
        if (preflight.eventType == XmlPullParser.START_TAG) {
            require(preflight.attributeCount <= 128)
            require((0 until preflight.attributeCount).sumOf { preflight.getAttributeValue(it).length.toLong() } <= 32768)
        }
        require(preflight.eventType != XmlPullParser.DOCDECL)
        if (preflight.eventType == XmlPullParser.ENTITY_REF) require(preflight.name in setOf("amp", "lt", "gt", "quot", "apos") || preflight.name.startsWith("#") && preflight.text != null)
        preflight.nextToken()
    }
    val documentAddress = documentUrl.toHttpUrl().also(::requireSourceUrl)
    val factory = DocumentBuilderFactory.newInstance().apply {
        // As in MalImport: declarations are rejected first because Android feature support varies.
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        runCatching { isXIncludeAware = false }
        isExpandEntityReferences = false; isValidating = false; isNamespaceAware = true
    }
    val parser = factory.newDocumentBuilder().apply { setEntityResolver { _, _ -> throw SAXException("External DASH entity rejected") } }
    val document = parser.parse(InputSource(StringReader(xml)))
    require(document.doctype == null && document.documentElement.localName == "MPD") { "Invalid DASH manifest" }
    val dvb = document.documentElement.getAttribute("profiles").split(',').any { it.trim().startsWith("urn:dvb:dash:profile:dvb-dash:") }
    data class Mirror(val url: HttpUrl, val priority: String = "1", val weight: String = "1", val service: String)
    fun service(value: String) = "source-" + com.anilili.data.extensions.extensionSha256(value.toByteArray())
    fun metadata(node: Element, mirror: Mirror) {
        if (dvb) {
            val namespace = document.documentElement.lookupNamespaceURI("dvb") ?: "urn:dvb:dash:profile:dvb-dash:2014"
            node.setAttributeNS(namespace, "dvb:priority", mirror.priority); node.setAttributeNS(namespace, "dvb:weight", mirror.weight)
            node.setAttribute("serviceLocation", mirror.service)
        } else if (node.hasAttribute("serviceLocation")) node.setAttribute("serviceLocation", service(node.getAttribute("serviceLocation")))
    }
    fun Node.elements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    val representationNodes = document.getElementsByTagNameNS("*", "Representation")
    require(representationNodes.length <= 2000)
    val ids = (0 until representationNodes.length).mapNotNull { (representationNodes.item(it) as Element).getAttribute("id").takeIf(String::isNotEmpty) }.toSet()
    var nodes = 0
    var estimatedBytes = xml.toByteArray(Charsets.UTF_8).size.toLong()
    fun reserve(bytes: Long) { require(bytes <= 4L * 1024 * 1024 - estimatedBytes) { "DASH rewrite expansion limit" }; estimatedBytes += bytes }
    fun absolute(raw: String, role: SourceVideoResource): String = references.base(documentAddress.toString()) + references.reference(raw, role, ids)
    fun validate(element: Element, depth: Int) {
        require(++nodes <= 10000 && depth <= 64 && element.attributes.length <= 128) { "DASH manifest shape limit" }
        require(element.namespaceURI != "http://www.w3.org/2001/XInclude" && (protected || element.localName != "ContentProtection")) { "DASH requires typed protected transport" }
        var attributeCharacters = 0L
        for (i in 0 until element.attributes.length) {
            val attribute = element.attributes.item(i)
            require(attribute.nodeValue.length <= 8192 && attribute.namespaceURI != "http://www.w3.org/1999/xlink") { "External DASH reference rejected" }
            attributeCharacters += attribute.nodeName.length + attribute.nodeValue.length
        }
        require(attributeCharacters <= 32768)
    }
    fun resolvedBase(parent: HttpUrl, base: Element): HttpUrl {
        val xmlBase = base.getAttributeNS("http://www.w3.org/XML/1998/namespace", "base")
        val container = if (xmlBase.isEmpty()) parent else requireNotNull(parent.resolve(xmlBase)).also(::requireSourceUrl)
        return requireNotNull(container.resolve(base.textContent.trim())).also(::requireSourceUrl)
    }
    fun walk(element: Element, inherited: List<Mirror>, depth: Int) {
        validate(element, depth)
        if (element.localName == "ContentProtection") {
            // The typed inline callback owns key delivery. Never forward XML license endpoints.
            element.elements().filterNot { it.localName == "pssh" && it.namespaceURI == "urn:mpeg:cenc:2013" }
                .forEach { element.removeChild(it) }
            val attributes = (0 until element.attributes.length).map { element.attributes.item(it) }
            attributes.filterNot { it.localName in setOf("schemeIdUri", "value", "default_KID") || it.nodeName.startsWith("xmlns") }
                .forEach { element.removeAttributeNode(it as org.w3c.dom.Attr) }
        }
        var parentBases = inherited
        val xmlBase = element.getAttributeNS("http://www.w3.org/XML/1998/namespace", "base")
        if (xmlBase.isNotEmpty()) {
            parentBases = inherited.map { it.copy(url = requireNotNull(it.url.resolve(xmlBase)).also(::requireSourceUrl)) }
            element.removeAttributeNS("http://www.w3.org/XML/1998/namespace", "base")
        }
        val baseElements = element.elements().filter { it.localName == "BaseURL" }
        require(baseElements.size <= 64 && parentBases.size.toLong() * maxOf(baseElements.size, 1) <= 64) { "DASH base URL limit" }
        baseElements.forEach { validate(it, depth + 1) }
        val bases = if (baseElements.isEmpty()) parentBases else baseElements.flatMap { base ->
            require(base.elements().isEmpty() && base.textContent.length <= 8192)
            parentBases.map { parent ->
                val target = resolvedBase(parent.url, base)
                if (dvb && !Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(base.textContent.trim())) parent.copy(url = target)
                else Mirror(target, base.getAttribute("dvb:priority").ifEmpty { "1" }, base.getAttribute("dvb:weight").ifEmpty { "1" },
                    service(base.getAttribute("serviceLocation").ifEmpty { target.toString() }))
            }
        }
        if (baseElements.isNotEmpty() || depth == 0 || xmlBase.isNotEmpty()) {
            reserve(bases.size * 1248L + baseElements.sumOf { base ->
                val attributes = (0 until base.attributes.length).sumOf { base.attributes.item(it).nodeValue.length.toLong() + base.attributes.item(it).nodeName.length + 4 }
                (parentBases.size - 1L).coerceAtLeast(0) * (attributes + 32) * 6
            })
            nodes += bases.size - baseElements.size; require(nodes <= 10000)
            val anchor = element.childNodes.let { children -> (0 until children.length).map { children.item(it) }.firstOrNull { it !in baseElements } }
            val replacements = if (baseElements.isEmpty()) bases.map { base ->
                document.createElementNS(element.namespaceURI, "BaseURL").apply { textContent = references.base(base.url.toString()); metadata(this, base) }
            } else baseElements.flatMapIndexed { baseIndex, base -> parentBases.mapIndexed { parentIndex, _ ->
                val mirror = bases[baseIndex * parentBases.size + parentIndex]
                (base.cloneNode(true) as Element).apply {
                    textContent = references.base(mirror.url.toString())
                    removeAttributeNS("http://www.w3.org/XML/1998/namespace", "base")
                    metadata(this, mirror)
                }
            } }
            baseElements.forEach { element.removeChild(it) }; replacements.forEach { element.insertBefore(it, anchor) }
        }
        val uriAttributes = when (element.localName) {
            "SegmentTemplate" -> listOf("media", "initialization", "index", "bitstreamSwitching")
            "SegmentURL" -> listOf("media", "index")
            "Initialization", "RepresentationIndex", "BitstreamSwitching" -> listOf("sourceURL")
            else -> emptyList()
        }
        fun attribute(name: String, replacement: String) {
            reserve((replacement.length - element.getAttribute(name).length).coerceAtLeast(0) * 6L)
            element.setAttribute(name, replacement)
        }
        uriAttributes.forEach { name -> if (element.hasAttribute(name))
            attribute(name, references.reference(element.getAttribute(name), SourceVideoResource.MEDIA, ids)) }
        if (element.localName == "Location") {
            val replacement = absolute(element.textContent.trim(), SourceVideoResource.DASH_MANIFEST)
            reserve((replacement.length - element.textContent.length).coerceAtLeast(0) * 6L); element.textContent = replacement
        }
        if (element.localName == "UTCTiming") {
            val scheme = element.getAttribute("schemeIdUri")
            if (scheme.matches(Regex("urn:mpeg:dash:utc:http-(iso|xsdate):201[24]")))
                attribute("value", absolute(element.getAttribute("value"), SourceVideoResource.CLOCK))
            else if (!scheme.matches(Regex("urn:mpeg:dash:utc:direct:201[24]")))
                element.setAttribute("value", "") // Media3 ignores the value for NTP/unsupported schemes.
        }
        element.elements().filter { it.localName != "BaseURL" }.forEach { walk(it, bases, depth + 1) }
    }
    walk(document.documentElement, listOf(Mirror(documentAddress, service = service(documentAddress.toString()))), 0)
    fun stripInstructions(node: Node) {
        for (i in node.childNodes.length - 1 downTo 0) {
            val child = node.childNodes.item(i)
            if (child.nodeType == Node.PROCESSING_INSTRUCTION_NODE) node.removeChild(child)
            else if (child is Element) stripInstructions(child)
        }
    }
    stripInstructions(document)
    val output = StringWriter()
    TransformerFactory.newInstance().newTransformer().apply { setOutputProperty(OutputKeys.ENCODING, "UTF-8") }
        .transform(DOMSource(document), StreamResult(output))
    return output.toString().also { require(it.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024) { "Rewritten DASH byte limit" } }
}
