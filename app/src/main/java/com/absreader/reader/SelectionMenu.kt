package com.absreader.reader

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem

/** Actions offered when the reader selects text in an EPUB. */
enum class SelectionAction(val title: String) {
    Highlight("Highlight"),
    Note("Note"),
    Define("Define"),
    Search("Search in book"),
    Copy("Copy"),
}

/** Adds our actions to the text-selection toolbar and forwards clicks. */
class SelectionMenu(private val onAction: (SelectionAction) -> Unit) : ActionMode.Callback {
    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        SelectionAction.entries.forEachIndexed { index, action ->
            if (action != SelectionAction.Copy) menu.add(Menu.NONE, ID_BASE + index, index, action.title)
        }
        return true
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        // Offer Copy only if the WebView didn't add its own.
        val copyId = ID_BASE + SelectionAction.Copy.ordinal
        if (menu.findItem(android.R.id.copy) == null && menu.findItem(copyId) == null) {
            menu.add(Menu.NONE, copyId, SelectionAction.entries.size, SelectionAction.Copy.title)
            return true
        }
        return false
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        val action = SelectionAction.entries.getOrNull(item.itemId - ID_BASE) ?: return false
        onAction(action)
        mode.finish()
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) = Unit

    private companion object {
        const val ID_BASE = 0x5e1
    }
}
