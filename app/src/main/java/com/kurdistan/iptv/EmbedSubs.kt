package com.kurdistan.iptv

import java.lang.ref.WeakReference

/**
 * Between Movies Online's web player (EmbedActivity, GitHub build only) and the
 * app's page in MainActivity, which knows how to find a film's subtitles and make
 * the Kurdish one. The player asks here; the page's answers come back here.
 * The page is held weakly: a closed MainActivity is never kept alive by this.
 */
object EmbedSubs {
    private var page: WeakReference<MainActivity>? = null

    /** what the player hears: (request id, "p" progress / "r" ready / "f" failed, value) */
    @Volatile var listener: ((String, String, String) -> Unit)? = null

    fun attach(a: MainActivity) { page = WeakReference(a) }
    fun detach(a: MainActivity) { if (page?.get() === a) page = null }

    /** runs [code] in the app's page; false when there is no page to ask */
    fun ask(code: String): Boolean {
        val a = page?.get() ?: return false
        if (a.isFinishing) return false
        a.runOnUiThread { a.runPageJs(code) }
        return true
    }

    fun emit(id: String, kind: String, value: String) { listener?.invoke(id, kind, value) }
}
