package app.televault.core

/** What one system-back press (or the on-screen Back button) does in the Vault. */
enum class VaultBackAction {
    /** Leave setup/unlock and return to the main app tabs. */
    ExitToMain,

    /** Clear the multi-select selection, stay in the Vault. */
    ClearSelection,

    /** Clear the album filter, stay in the Vault. */
    ClearAlbumFilter,

    /** Leave Vault Trash, back to the Vault file list. */
    LeaveTrash,

    /** Lock the Vault and return to the main app tabs. */
    LockAndExit,
}

/**
 * Layered Vault back navigation: the innermost layer is undone
 * first, so the user is never trapped and never thrown out of the
 * Vault by a back press that was meant for a selection or Trash.
 * Dialogs (viewer, settings, rename, delete, media picker) handle
 * their own back press before this is consulted.
 */
fun vaultBackAction(
    unlocked: Boolean,
    hasSelection: Boolean,
    hasAlbumFilter: Boolean,
    inTrash: Boolean,
): VaultBackAction = when {
    !unlocked -> VaultBackAction.ExitToMain
    hasSelection -> VaultBackAction.ClearSelection
    hasAlbumFilter -> VaultBackAction.ClearAlbumFilter
    inTrash -> VaultBackAction.LeaveTrash
    else -> VaultBackAction.LockAndExit
}
