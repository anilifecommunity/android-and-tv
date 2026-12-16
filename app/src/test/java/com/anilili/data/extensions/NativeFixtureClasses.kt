package com.anilili.data.extensions

import java.io.File
import java.net.JarURLConnection

/** Include Kotlin coroutine/lambda bytecode as well as nested fixture types in the real JVM archive. */
internal fun nativeFixtureClasses(loader: ClassLoader, prefix: String): Map<String, ByteArray> {
    val path = prefix.replace('.', '/')
    val location = requireNotNull(loader.getResource("$path.class"))
    fun matches(name: String) = name == "$path.class" || name.startsWith("$path\$") && name.endsWith(".class")
    val entries = when (location.protocol) {
        "file" -> {
            val directory = File(location.toURI()).parentFile
            val parent = path.substringBeforeLast('/')
            requireNotNull(directory.listFiles()).filter { matches("$parent/${it.name}") }
                .associate { "$parent/${it.name}" to it.readBytes() }
        }
        "jar" -> (location.openConnection() as JarURLConnection).jarFile.let { jar ->
            jar.entries().asSequence().filter { matches(it.name) }.associate { entry ->
                require(entry.size in 1..262144)
                entry.name to jar.getInputStream(entry).use { it.readBytes() }
            }
        }
        else -> error("Unsupported fixture class location")
    }
    require(entries.size in 1..128 && entries.values.sumOf { it.size.toLong() } <= 4 * 1024 * 1024)
    return entries
}
