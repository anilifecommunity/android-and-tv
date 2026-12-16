package com.anilili.data.extensions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Native-format metadata is unverified until the registry's separate publisher/code review. */
internal class CloudStreamRepositoryManifest(
    val url: String,
    val name: String,
    val description: String?,
    val pluginLists: List<String>,
    val iconUrl: String?,
    val metadataSha256: String,
) {
    override fun toString(): String = "CloudStreamRepositoryManifest"
}

internal class CloudStreamPluginOffer(
    val repositoryUrl: String,
    val listUrl: String,
    val internalName: String,
    val explicitPackageIdentity: Boolean,
    val name: String,
    val downloadUrl: String,
    val declaredVersion: Int?,
    val language: String?,
    val tvTypes: List<String>,
    val iconUrl: String?,
    val metadataSha256: String,
) {
    // Keep the native identity (including its labelled legacy fallback), never a version/path.
    val packageKey: String = cloudStreamPackageKey(repositoryUrl, internalName)
    val offerKey: String = identity("cloudstream-offer-v1", repositoryUrl, listUrl, internalName, metadataSha256)
    override fun toString(): String = "CloudStreamPluginOffer"
}

private fun identity(vararg values: String): String = extensionSha256(extensionCanonical(JsonArray(values.map(::JsonPrimitive))))
internal fun cloudStreamPackageKey(repository: String, nativeId: String): String = identity("cloudstream-package-v1", repository, nativeId)

/** Parser only: no downloads, package caching, native code or trust changes during inventory. */
internal object CloudStreamRepositoryFormat {
    private const val MAX_METADATA = 1024 * 1024

    fun repositoryUrl(input: String): String = publicUrl(input.trim(), false, 512)

    suspend fun manifest(address: String, bytes: ByteArray): CloudStreamRepositoryManifest = withContext(Dispatchers.Default) {
        val url = repositoryUrl(address)
        val row = extensionJson(bytes, MAX_METADATA)
        row["manifestVersion"]?.let { require(it.extensionInteger(1, 1) == 1L) { "Unsupported native repository format" } }
        val lists = row.getValue("pluginLists").extensionArray(64).map { publicUrl(it.extensionString(512), false, 512) }.distinct()
        CloudStreamRepositoryManifest(url, text(row, "name", 128)?.takeIf { it.isNotBlank() } ?: url.toHttpUrl().host,
            text(row, "description", 4096, multiline = true), lists, text(row, "iconUrl", 8192)?.takeIf(String::isNotEmpty)?.let { publicUrl(it, true, 8192) },
            extensionSha256(extensionCanonical(row)))
    }

    suspend fun plugins(repository: CloudStreamRepositoryManifest, address: String, bytes: ByteArray): List<CloudStreamPluginOffer> = withContext(Dispatchers.Default) {
        val list = publicUrl(address, false, 512)
        require(list in repository.pluginLists) { "Plugin list is not part of the reviewed repository" }
        require(bytes.size in 1..MAX_METADATA) { "Native repository metadata byte limit" }
        // Reuse the duplicate-key/complexity-safe parser without allowing trailing array data.
        val prefix = "{\"items\":".toByteArray()
        val framed = ByteArray(prefix.size + bytes.size + 1)
        prefix.copyInto(framed); bytes.copyInto(framed, prefix.size); framed[framed.lastIndex] = '}'.code.toByte()
        val value = extensionJson(framed, MAX_METADATA + prefix.size + 1).also { it.fields("items") }
        value.getValue("items").extensionArray(5000).map { raw ->
            val row = raw.extensionObject()
            val declaredName = text(row, "name", 128)?.takeIf { it.isNotBlank() }
            val explicitName = text(row, "internalName", 128)?.takeIf { it.isNotBlank() }
            val internalName = explicitName ?: requireNotNull(declaredName) { "Native package identity is missing" }
            val version = row["version"]?.takeUnless { it == JsonNull }?.let { rawVersion ->
                val primitive = rawVersion as? JsonPrimitive ?: error("Invalid native version")
                require(Regex("-?(?:0|[1-9][0-9]*)").matches(primitive.content)) { "Invalid native version" }
                requireNotNull(primitive.longOrNull).also { require(it in -1..Int.MAX_VALUE.toLong()) }.toInt()
            }
            CloudStreamPluginOffer(repository.url, list, internalName, explicitName != null, declaredName ?: internalName,
                publicUrl(row.getValue("url").extensionString(8192), true, 8192), version,
                text(row, "language", 16)?.takeIf(String::isNotEmpty),
                row["tvTypes"]?.takeUnless { it == JsonNull }?.extensionArray(64)?.map { entry ->
                    entry.extensionString(64).also { require(it.none { c -> c < ' ' || c == '\u007f' }) }
                }.orEmpty().distinct(),
                text(row, "iconUrl", 8192)?.takeIf(String::isNotEmpty)?.let { publicUrl(it, true, 8192) },
                extensionSha256(extensionCanonical(row)))
        }.distinctBy { it.offerKey }
    }

    private fun text(row: JsonObject, key: String, limit: Int, multiline: Boolean = false): String? = row.sourceText(key, limit)?.also {
        require(it.none { c -> (c < ' ' && !(multiline && c in "\n\r\t")) || c == '\u007f' }) { "Invalid native metadata text" }
    }

    private fun publicUrl(raw: String, query: Boolean, limit: Int): String {
        require(raw.length in 1..limit && raw.none { it <= ' ' || it == '\\' || it == '\u007f' }) { "Invalid native repository URL" }
        val url = requireNotNull(raw.toHttpUrlOrNull()) { "Invalid native repository URL" }
        requireSourceUrl(url)
        require(query || url.query == null) { "Native repository identity cannot contain private query parameters" }
        return url.toString()
    }
}
