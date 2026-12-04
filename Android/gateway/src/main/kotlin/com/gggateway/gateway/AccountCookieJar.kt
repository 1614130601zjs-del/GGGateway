package com.gggateway.gateway

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The caller supplies exactly one account's cookies and stores the returned state with that account. */
object AccountCookieJar {
    private val authenticationCookieNames = setOf(
        "SID", "HSID", "SSID", "APISID", "SAPISID", "LSID", "OSID", "SIDCC",
        "__Secure-1PAPISID", "__Secure-3PAPISID", "__Secure-1PSID", "__Secure-3PSID",
        "__Secure-1PSIDTS", "__Secure-3PSIDTS", "__Secure-1PSIDCC", "__Secure-3PSIDCC",
    )

    fun header(cookies: List<CookieSeed>, url: String, now: Long = System.currentTimeMillis() / 1000): String {
        val target = url.toHttpUrlOrNull() ?: return ""
        if (!CookieImport.allowedDomain(target.host)) return ""
        return cookies.asSequence()
            .filter { it.expires == null || it.expires > now }
            .mapNotNull { it.matchingCookie() }
            .filter { it.matches(target) }
            .sortedByDescending { it.path.length }
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun accept(cookies: List<CookieSeed>, url: String, headers: List<String>): List<CookieSeed> =
        merge(cookies, url, headers, browserSnapshot = false)

    fun restore(cookies: List<CookieSeed>, url: String, headers: List<String>): List<CookieSeed> =
        merge(cookies, url, headers, browserSnapshot = true)

    fun matchesBrowserAuthentication(cookies: List<CookieSeed>, url: String, browserHeader: String): Boolean {
        // Preserve the order of same-name authentication cookies across scopes.
        fun byName(value: String) = CookieImport.parseHeader(value)
            .filter { it.first in authenticationCookieNames }
            .groupBy({ it.first }, { it.second })
        return byName(header(cookies, url)) == byName(browserHeader)
    }

    private fun merge(cookies: List<CookieSeed>, url: String, headers: List<String>, browserSnapshot: Boolean): List<CookieSeed> {
        val source = url.toHttpUrlOrNull()?.takeIf { it.isHttps && CookieImport.allowedDomain(it.host) } ?: return cookies
        val now = System.currentTimeMillis()
        val current = cookies.filter { it.expires == null || it.expires > now / 1000 }.associateByTo(linkedMapOf()) { it.key() }
        for (header in headers) {
            val attributes = header.split(';').drop(1).associate {
                it.substringBefore('=').trim().lowercase() to it.substringAfter('=', "").trim()
            }
            // A partitioned cookie requires a partition key, which an account jar cannot infer.
            if ("partitioned" in attributes) continue
            val cookie = Cookie.parse(source, header) ?: continue
            if (!CookieImport.allowedDomain(cookie.domain)) continue
            // WebView exports the canonical domain, including a leading dot only for domain cookies.
            val hostOnly = if (browserSnapshot) attributes["domain"]?.startsWith('.') != true else cookie.hostOnly
            if (hostOnly && cookie.domain != source.host) continue
            val record = CookieSeed(
                name = cookie.name,
                content = cookie.value,
                domain = if (hostOnly) cookie.domain else ".${cookie.domain}",
                path = cookie.path,
                expires = if (cookie.persistent) cookie.expiresAt / 1000 else null,
                secure = cookie.secure,
                httpOnly = cookie.httpOnly,
                sameSite = attributes["samesite"]?.lowercase()?.replaceFirstChar(Char::uppercaseChar)
                    ?.takeIf { it in setOf("Lax", "Strict", "None") },
            )
            if (cookie.expiresAt <= now) current.remove(record.key()) else current[record.key()] = record
        }
        return current.values.toList()
    }

    private fun CookieSeed.key() = Triple(name, domain, path)

    private fun CookieSeed.matchingCookie(): Cookie? = runCatching {
        require(CookieImport.allowedDomain(domain))
        val builder = Cookie.Builder().name(name).value(content).path(path)
        if (domain.startsWith('.')) builder.domain(domain.removePrefix(".")) else builder.hostOnlyDomain(domain)
        if (secure) builder.secure()
        builder.build()
    }.getOrNull()
}
