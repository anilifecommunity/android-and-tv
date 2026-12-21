package com.anilili.data.extensions

import org.junit.Assert.*
import org.junit.Test

class SourceCatalogContinuationTest {
    private val owner = "a".repeat(64)
    private val installation = InstalledExtensionSource(owner, "https://repository.example/extensions/",
        "quickjs:fixture", "Fixture", "1", 1, "b".repeat(64), 1, true, null)
    private val authority = SourceResourceAuthority(installation, "viewer", "c".repeat(64), "d".repeat(64))
    private fun request(owner: String = this.owner, route: String = "home", method: SourceMethod = SourceMethod.POPULAR,
        query: String = "", category: String = "sub", section: String? = "popular") =
        SourceCatalogRequest(owner, route, method, query, category, section)

    @Test fun `continuations bind the exact window and cannot leak into another catalogue`() {
        val request = request()
        val cursor = requireNotNull(SourceCatalogContinuation.after(request, authority, 1, 0, 23, true))
        cursor.requireRequest(request, 2)
        val foreign = listOf(request(owner = "e".repeat(64)), request(route = "browse"),
            request(method = SourceMethod.SEARCH), request(query = "private query"),
            request(category = "dub"), request(section = "latest"), request(section = null))
        foreign.forEach { assertTrue(runCatching { cursor.requireRequest(it, 2) }.exceptionOrNull() is IllegalArgumentException) }
        assertTrue(runCatching { cursor.requireRequest(request, 3) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("SourceCatalogContinuation", cursor.toString())
        assertEquals("SourceCatalogRequest", foreign[3].toString())
    }

    @Test fun `raw count advances each window independently and retry never consumes it`() {
        val first = requireNotNull(SourceCatalogContinuation.after(request(), authority, 1, 0, 23, true))
        val other = requireNotNull(SourceCatalogContinuation.after(request(section = "latest"), authority, 1, 0, 7, true))
        repeat(3) { first.requireRequest(request(), 2) }
        val next = requireNotNull(SourceCatalogContinuation.after(request(), authority, 2, first.rawOffset, 11, true))
        assertEquals(23, first.rawOffset)
        assertEquals(34, next.rawOffset)
        assertEquals(7, other.rawOffset)
        assertSame(authority, next.authority)
        assertNull(SourceCatalogContinuation.after(request(), authority, 3, next.rawOffset, 1, false))
        assertNull(SourceCatalogContinuation.after(request(), authority, 10_000, 2999700, 300, true))
        assertNull(SourceCatalogContinuation.after(request(), authority, 1, 0, 0, null))
        assertTrue(runCatching { SourceCatalogContinuation.after(request(), authority, 1, 0, 301, true) }.isFailure)
    }
}
