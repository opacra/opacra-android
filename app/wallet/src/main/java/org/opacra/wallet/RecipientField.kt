// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.content.Context
import android.os.Bundle
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText

/** Recipient input allows paste and editing. Address export is a separate explicit action. */
internal class RecipientField(context: Context) : EditText(context) {
    private fun exports(id: Int) = id == android.R.id.copy || id == android.R.id.cut ||
        id == android.R.id.shareText

    init {
        val policy = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu) = true
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                for (i in menu.size() - 1 downTo 0) {
                    val item = menu.getItem(i)
                    if (exports(item.itemId) || item.intent?.action == android.content.Intent.ACTION_PROCESS_TEXT)
                        menu.removeItem(item.itemId)
                }
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem) =
                exports(item.itemId) || item.intent?.action == android.content.Intent.ACTION_PROCESS_TEXT
            override fun onDestroyActionMode(mode: ActionMode) = Unit
        }
        customSelectionActionModeCallback = policy
        customInsertionActionModeCallback = policy
    }

    override fun onTextContextMenuItem(id: Int) = if (exports(id)) true else super.onTextContextMenuItem(id)
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_COPY || action == AccessibilityNodeInfo.ACTION_CUT) return false
        return super.performAccessibilityAction(action, arguments)
    }
}
