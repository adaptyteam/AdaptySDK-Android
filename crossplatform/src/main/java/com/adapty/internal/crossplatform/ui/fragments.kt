package com.adapty.internal.crossplatform.ui

import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager

internal fun DialogFragment.showAllowingStateLoss(manager: FragmentManager, tag: String) {
    manager.beginTransaction()
        .setReorderingAllowed(true)
        .add(this, tag)
        .commitAllowingStateLoss()
}
