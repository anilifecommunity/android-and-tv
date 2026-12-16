package com.anilili.playback

import com.anilili.data.extensions.SourceVideoResource
import com.anilili.data.extensions.requireSourceUrl
import java.util.UUID
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Identifier hosts never resolve or connect: only the owning source Call.Factory handles them. */
internal class SourceDashReferences(private val monitor: Any, private val reserve: (Int, Long) -> Unit,
    private val parent: SourceDashReferences? = null) {
    internal class Resolved(val url: HttpUrl, val resource: SourceVideoResource) {
        override fun toString() = "SourceDashReference"
    }
    private class Template(val parsed: SourceDashTemplate, val resource: SourceVideoResource, val ids: Set<String>)
    private data class TemplateKey(val raw: String, val resource: SourceVideoResource, val ids: Set<String>) {
        override fun toString() = "SourceDashTemplateKey"
    }
    private val bases = mutableMapOf<String, HttpUrl>()
    private val baseKeys = mutableMapOf<HttpUrl, String>()
    private val templates = mutableMapOf<String, Template>()
    private val templateKeys = mutableMapOf<TemplateKey, String>()
    private var closed = false
    private fun current() { check(!closed && parent?.closed != true) { "DASH references retired" } }
    fun base(remote: String): String = synchronized(monitor) {
        current()
        val url = remote.toHttpUrl().also(::requireSourceUrl)
        val token = baseKeys[url] ?: parent?.baseKeys?.get(url) ?: token().also {
            reserve(1, remote.length.toLong()); bases[it] = url; baseKeys[url] = it
        }
        "https://$token.$SUFFIX/"
    }
    fun reference(raw: String, resource: SourceVideoResource, representationIds: Set<String>): String = synchronized(monitor) {
        current()
        require(resource in setOf(SourceVideoResource.MEDIA, SourceVideoResource.DASH_MANIFEST, SourceVideoResource.CLOCK))
        val parsed = SourceDashTemplate(raw)
        val ids = if (parsed.requiresRepresentationIds) representationIds.toSet() else emptySet()
        require(ids.size <= 2000 && ids.all { it.length in 1..128 && it.matches(Regex("[\\p{L}\\p{N}_.-]+")) })
        val key = TemplateKey(raw, resource, ids)
        val existing = templateKeys[key] ?: parent?.templateKeys?.get(key)
        val token = existing ?: token().also {
            reserve(1, raw.length.toLong() + ids.sumOf { id -> id.length.toLong() })
            templates[it] = Template(parsed, resource, key.ids); templateKeys[key] = it
        }
        requireNotNull(templates[token] ?: parent?.templates?.get(token)).parsed.reference(token)
    }
    fun resolve(address: String): Resolved? = synchronized(monitor) {
        try {
            current()
            if (address.length > 16384 || !address.startsWith("https://")) return@synchronized null
            val url = address.toHttpUrl()
            if (url.scheme != "https" || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()
                || url.query != null || url.fragment != null || !url.host.endsWith(".$SUFFIX")) return@synchronized null
            val token = url.host.removeSuffix(".$SUFFIX")
            val base = bases[token] ?: parent?.bases?.get(token) ?: return@synchronized null
            if (url.encodedPath == "/") return@synchronized Resolved(base, SourceVideoResource.MEDIA)
            val parts = url.pathSegments
            if (parts.size < 2 || parts[0] != "t") return@synchronized null
            val template = templates[parts[1]] ?: parent?.templates?.get(parts[1]) ?: return@synchronized null
            val captures = parts.drop(2).map { require(it.startsWith("x")); it.removePrefix("x") }
            val target = base.resolve(template.parsed.render(captures, template.ids))?.also(::requireSourceUrl)
                ?: return@synchronized null
            Resolved(target, template.resource)
        } catch (_: Exception) { null }
    }
    fun transaction(action: (SourceDashReferences) -> String): String {
        var count = 0; var bytes = 0L
        val staged = synchronized(monitor) {
            current(); check(parent == null)
            SourceDashReferences(monitor, { added, weight ->
                require(added <= 10000 - count && weight <= 2L * 1024 * 1024 - bytes) { "DASH staging reference limit" }
                count += added; bytes += weight
            }, this)
        }
        try {
            val result = action(staged)
            synchronized(monitor) {
                current(); staged.current(); reserve(count, bytes)
                bases.putAll(staged.bases); baseKeys.putAll(staged.baseKeys)
                templates.putAll(staged.templates); templateKeys.putAll(staged.templateKeys)
            }
            return result
        } finally { synchronized(monitor) { staged.closed = true } }
    }
    fun clear() = synchronized(monitor) { closed = true; bases.clear(); baseKeys.clear(); templates.clear(); templateKeys.clear() }
    override fun toString() = "SourceDashReferences"
    private fun token() = UUID.randomUUID().toString().replace("-", "")
    private companion object { const val SUFFIX = "anilife-source.invalid" }
}
