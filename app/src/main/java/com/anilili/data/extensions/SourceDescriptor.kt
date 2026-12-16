package com.anilili.data.extensions

import com.anilili.data.model.MediaKind

/** Catalogue metadata only; this never grants installation, publisher or execution authority. */
interface SourceDescriptor {
    val engine: String
    val sourceId: String
    val identity: String
    val name: String
    val version: String
    val versionCode: Long
    val capabilities: Set<String>
    val contentKinds: Set<MediaKind>
    val humanLanguages: List<String>
    val visibility: String
}
