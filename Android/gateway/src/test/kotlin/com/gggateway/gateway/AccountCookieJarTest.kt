package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountCookieJarTest {
    @Test fun importedCookiesKeepTheirHostPathExpiryAndSecureScope() {
        val cookies = CookieImport.parse("""
            {"cookies":[
                {"name":"SAPISID","value":"wide","domain":".google.com"},
                {"name":"SAPISID","value":"specific","domain":"aistudio.google.com","hostOnly":true,"path":"/u/1"},
                {"name":"SID","value":"expired","domain":".google.com","expires":1}
            ]}
        """.trimIndent())
        assertEquals("SAPISID=specific; SAPISID=wide", AccountCookieJar.header(cookies, "https://aistudio.google.com/u/1/chat"))
        assertEquals("SAPISID=wide", AccountCookieJar.header(cookies, "https://accounts.google.com/u/1/chat"))
        assertEquals("SAPISID=wide", AccountCookieJar.header(cookies, "https://aistudio.google.com/u/10/chat"))
        assertEquals("", AccountCookieJar.header(cookies, "http://aistudio.google.com/u/1/chat"))
        assertEquals("", AccountCookieJar.header(cookies, "https://google.com.example.invalid/"))
    }

    @Test fun browserSnapshotPreservesCanonicalHostOnlyAndDomainCookies() {
        val cookies = AccountCookieJar.restore(emptyList(), "https://aistudio.google.com/", listOf(
            "SAPISID=shared; domain=.google.com; path=/; Secure; HttpOnly",
            "SID=host; domain=aistudio.google.com; path=/; Secure; SameSite=Lax",
        ))
        assertEquals("SAPISID=shared; SID=host", AccountCookieJar.header(cookies, "https://aistudio.google.com/"))
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(cookies, "https://aistudio.google.com/", "SID=host; SAPISID=shared"))
        assertEquals("SAPISID=shared", AccountCookieJar.header(cookies, "https://sub.aistudio.google.com/"))
        assertTrue(cookies.first().httpOnly)
        assertEquals("Lax", cookies.last().sameSite)
    }

    @Test fun browserExportToleratesUnrelatedCookiesAndChecksAuthenticationScopes() {
        val url = "https://aistudio.google.com/u/1/chat"
        val cookies = AccountCookieJar.restore(emptyList(), url, listOf(
            "SAPISID=shared; domain=.google.com; path=/; Secure",
            "SAPISID=account; domain=aistudio.google.com; path=/u/1; Secure",
            "__Secure-1PSID=session; domain=.google.com; path=/; Secure; HttpOnly",
            "preferences=browser; domain=aistudio.google.com; path=/; Secure; Partitioned",
            "setting=stored; domain=aistudio.google.com; path=/; Secure",
        ))
        assertFalse(cookies.any { it.name == "preferences" })
        assertTrue(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "preferences=browser; SAPISID=account; setting=changed; __Secure-1PSID=session; SAPISID=shared"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=shared; SAPISID=account; __Secure-1PSID=session"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=account; SAPISID=shared; __Secure-1PSID=other"))
        assertFalse(AccountCookieJar.matchesBrowserAuthentication(cookies, url,
            "SAPISID=account; SAPISID=shared; __Secure-1PSID=session; SID=missing-from-export"))
    }

    @Test fun renewalsUpdateOnlyTheAccountAndCredentialRevisionThatIssuedTheRequest() = runBlocking {
        val a = Account(label = "A", cookieSource = AccountCookieSource.JAR, storedCookies = listOf(CookieSeed("SAPISID", "a", ".google.com")))
        val b = Account(label = "B", cookieSource = AccountCookieSource.JAR, storedCookies = listOf(CookieSeed("SAPISID", "b", ".google.com")))
        val state = GatewayState(GatewayPreferences(accounts = listOf(a, b))) {}
        val url = "https://aistudio.google.com/"
        suspend fun renew(account: Account, header: String) {
            state.updateAccount(account.id, account.revision) {
                it.copy(storedCookies = AccountCookieJar.accept(it.storedCookies, url, listOf(header)))
            }
        }
        renew(a, "SAPISID=renewed; Domain=google.com; Path=/; Secure")
        assertEquals("SAPISID=renewed", AccountCookieJar.header(state.account(a.id)!!.storedCookies, url))
        assertEquals("SAPISID=b", AccountCookieJar.header(state.account(b.id)!!.storedCookies, url))
        state.updateAccount(a.id, a.revision) { it.replaceLogin(signedIn = false) }
        renew(a, "SAPISID=late; Domain=google.com; Path=/; Secure")
        assertEquals("", AccountCookieJar.header(state.account(a.id)!!.storedCookies, url))
        renew(b, "SAPISID=; Domain=google.com; Path=/; Max-Age=0")
        assertEquals("", AccountCookieJar.header(state.account(b.id)!!.storedCookies, url))
        assertFalse(a.storedCookies.first().toString().contains("content="))
    }
}
