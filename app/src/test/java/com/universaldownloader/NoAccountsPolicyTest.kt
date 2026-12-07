package com.universaldownloader

import com.universaldownloader.ui.AppDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.0.10 — the app has NO account connection and downloads are ALWAYS
 * anonymous. Source-level guards, so the Accounts tab, the "connected"
 * state or a cookie/session mechanism cannot come back unnoticed:
 *  (i)   exactly 2 navigation destinations, no Accounts route;
 *  (ii)  no ConnectedAccountsStore / "connected" state anywhere;
 *  (iii) no --cookies / CookieManager / login mechanism in extraction or
 *        download code; CookieManager only in AnonymousBrowserSession, and
 *        only to delete/refuse cookies.
 * Gradle runs unit tests with the module directory as working dir, so the
 * sources are at src/main/java (override with -Dud.src=<path>).
 */
class NoAccountsPolicyTest {

    private val srcRoot: File by lazy {
        listOfNotNull(System.getProperty("ud.src"), "src/main/java", "app/src/main/java")
            .map { File(it) }
            .firstOrNull { File(it, "com/universaldownloader").isDirectory }
            ?: error("Fontes não encontradas (working dir: ${File(".").absolutePath})")
    }

    private val pkg get() = File(srcRoot, "com/universaldownloader")

    private fun ktFiles(dir: File = pkg) = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Source text without comments (so the history in KDoc does not count). */
    private fun code(file: File): String =
        file.readText()
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .lines().joinToString("\n") { it.substringBefore("//") }

    // ---------------------------------------------------------------- (i)

    @Test
    fun navHasExactlyTwoDestinationsAndNoAccounts() {
        assertEquals(2, AppDestination.count)
        assertEquals(listOf("HOME", "BROWSER"), AppDestination.entries.map { it.name })
        assertEquals(listOf("Início", "Navegador"), AppDestination.entries.map { it.label })
        val navTabs = code(File(pkg, "ui/glass/LiquidGlass.kt")).substringAfter("NavTabs = listOf(").substringBefore(")\n")
        assertEquals("A cápsula tem exatamente 2 abas", 2, Regex("NavTab\\(").findAll(navTabs).count())
        assertFalse("Sem aba Contas na cápsula", navTabs.contains("Contas"))
        val activity = code(File(pkg, "ui/MainActivity.kt"))
        assertFalse(activity.contains("AccountsScreen"))
        assertFalse(activity.contains("LoginBrowser"))
        assertTrue("Pager usa AppDestination.count", activity.contains("AppDestination.count"))
    }

    // --------------------------------------------------------------- (ii)

    @Test
    fun noAccountFilesOrConnectedStateRemain() {
        listOf("ConnectedAccountsStore.kt", "AccountsScreen.kt", "AccountsViewModel.kt").forEach { name ->
            assertTrue("$name não pode existir", ktFiles().none { it.name == name })
        }
        val banned = listOf(
            "ConnectedAccountsStore", "AccountsViewModel", "AccountsScreen", "markConnected",
            "isConnected", "connectedAt", "onLoginCompleted", "onLoginFinished", "onNavigateToAccounts",
            "Já fiz login", "Conectar conta"
        )
        ktFiles().forEach { file ->
            val text = code(file)
            banned.forEach { word -> assertFalse("${file.name} ainda contém \"$word\"", text.contains(word)) }
        }
    }

    // -------------------------------------------------------------- (iii)

    @Test
    fun extractionAndDownloadAreAnonymous() {
        val core = ktFiles(File(pkg, "core"))
        assertTrue(core.isNotEmpty())
        val banned = listOf(
            "\"--cookies\"", "cookies-from-browser", "CookieManager", "\"--username\"", "\"--password\"",
            "\"--netrc\"", "\"--add-header\"", "\"--user-agent\"", "po_token", "visitor_data", "getCookie("
        )
        core.forEach { file ->
            val text = code(file)
            banned.forEach { word -> assertFalse("${file.name} (extração/download) contém $word", text.contains(word)) }
        }
    }

    @Test
    fun cookieManagerOnlyDeletesOrRefusesInAnonymousBrowserSession() {
        ktFiles().forEach { file ->
            val text = code(file)
            if (file.name != "AnonymousBrowserSession.kt") {
                assertFalse("${file.name} não pode usar CookieManager", text.contains("CookieManager"))
                assertFalse("${file.name} não pode usar --cookies", text.contains("--cookies"))
            }
        }
        val session = code(File(pkg, "browser/AnonymousBrowserSession.kt"))
        val calls = Regex("CookieManager\\.getInstance\\(\\)\\.(\\w+)").findAll(session).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("setAcceptThirdPartyCookies", "removeAllCookies"), calls)
        assertFalse("Nunca lê cookies", session.contains("getCookie"))
    }
}
