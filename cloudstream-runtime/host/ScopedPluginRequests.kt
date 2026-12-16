package com.lagradost.cloudstream3

import com.lagradost.nicehttp.NiceFile
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ResponseParser
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.RequestBody

/** Binary SDK calls use a fresh header/cookie-default owner; the host supplies private transport. */
internal class ScopedPluginRequests(client: OkHttpClient, parser: ResponseParser?) : Requests(
    baseClient = client, responseParser = parser, defaultHeaders = mapOf("user-agent" to USER_AGENT), defaultTimeOut = 30,
) {
    override suspend fun custom(method: String, url: String, headers: Map<String, String>, referer: String?,
        params: Map<String, String>, cookies: Map<String, String>, data: Map<String, String>?, files: List<NiceFile>?,
        json: Any?, requestBody: RequestBody?, allowRedirects: Boolean, cacheTime: Int, cacheUnit: TimeUnit,
        timeout: Long, interceptor: Interceptor?, verify: Boolean, responseParser: ResponseParser?): NiceResponse {
        require(verify) { "Native source TLS verification cannot be disabled" }
        return super.custom(method, url, headers, referer, params, cookies, data, files, json, requestBody,
            allowRedirects, cacheTime, cacheUnit, if (timeout <= 0) 30 else timeout.coerceAtMost(60), interceptor, true, responseParser)
    }
}
