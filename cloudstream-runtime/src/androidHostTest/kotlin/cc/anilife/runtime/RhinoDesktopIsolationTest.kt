package cc.anilife.runtime

import java.net.URLClassLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mozilla.javascript.Context

class RhinoDesktopIsolationTest {
    @Test fun interpretedExtractionWorksWhenDesktopLinkerClassesAreUnavailable() {
        val archive = Context::class.java.protectionDomain.codeSource.location
        val loader = object : URLClassLoader(arrayOf(archive), Context::class.java.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("jdk.dynalink.") || name.startsWith("java.lang.management.")) {
                    throw ClassNotFoundException(name)
                }
                if (name.startsWith("org.mozilla.")) {
                    return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
                return super.loadClass(name, resolve)
            }
        }
        loader.use {
            assertThrows(ClassNotFoundException::class.java) { it.loadClass("jdk.dynalink.DynamicLinker") }
            val type = it.loadClass("org.mozilla.javascript.Context")
            val context = type.getMethod("enter").invoke(null)
            try {
                type.getMethod("setInterpretedMode", Boolean::class.javaPrimitiveType).invoke(context, true)
                val scope = type.getMethod("initSafeStandardObjects").invoke(context)
                val evaluate = type.getMethod(
                    "evaluateString", it.loadClass("org.mozilla.javascript.Scriptable"),
                    String::class.java, String::class.java, Int::class.javaPrimitiveType, Any::class.java,
                )
                val result = evaluate.invoke(context, scope,
                    "['https:', '', 'example.invalid', 'video.m3u8'].join('/')", "isolated-extractor", 1, null)
                assertEquals("https://example.invalid/video.m3u8", result.toString())
            } finally {
                type.getMethod("exit").invoke(null)
            }
        }
    }
}
