package com.adapty.internal.crossplatform.ui

import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import java.lang.ref.WeakReference

internal class ShownEmbeddedView<F : DialogFragment> {

    private class Shown<F>(
        val viewId: String,
        val host: WeakReference<FragmentActivity>,
        val fragment: WeakReference<F>,
    )

    @Volatile
    private var shown: Shown<F>? = null

    fun set(viewId: String, host: FragmentActivity, fragment: F) {
        shown = Shown(viewId, WeakReference(host), WeakReference(fragment))
    }

    fun clear(viewId: String): F? {
        val cleared = shown?.takeIf { it.viewId == viewId } ?: return null
        shown = null
        return cleared.fragment.get()
    }

    fun isShownIn(currentHost: FragmentActivity): Boolean {
        val shown = shown ?: return false
        return shown.host.get()?.isDestroyed == false ||
            currentHost.supportFragmentManager.findFragmentByTag(shown.viewId) != null
    }
}
