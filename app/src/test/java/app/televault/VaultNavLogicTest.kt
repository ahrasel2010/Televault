package app.televault

import app.televault.core.VaultBackAction
import app.televault.core.vaultBackAction
import org.junit.Assert.assertEquals
import org.junit.Test

class VaultNavLogicTest {
    @Test
    fun `setup and unlock back exits to main app`() {
        assertEquals(
            VaultBackAction.ExitToMain,
            vaultBackAction(
                unlocked = false,
                hasSelection = false,
                hasAlbumFilter = false,
                inTrash = false,
            ),
        )
    }

    @Test
    fun `unlocked back locks and exits when nothing is layered`() {
        assertEquals(
            VaultBackAction.LockAndExit,
            vaultBackAction(
                unlocked = true,
                hasSelection = false,
                hasAlbumFilter = false,
                inTrash = false,
            ),
        )
    }

    @Test
    fun `selection is cleared before leaving trash or vault`() {
        assertEquals(
            VaultBackAction.ClearSelection,
            vaultBackAction(
                unlocked = true,
                hasSelection = true,
                hasAlbumFilter = true,
                inTrash = true,
            ),
        )
    }

    @Test
    fun `album filter is cleared before leaving trash`() {
        assertEquals(
            VaultBackAction.ClearAlbumFilter,
            vaultBackAction(
                unlocked = true,
                hasSelection = false,
                hasAlbumFilter = true,
                inTrash = true,
            ),
        )
    }

    @Test
    fun `trash back returns to vault list, not out of vault`() {
        assertEquals(
            VaultBackAction.LeaveTrash,
            vaultBackAction(
                unlocked = true,
                hasSelection = false,
                hasAlbumFilter = false,
                inTrash = true,
            ),
        )
    }
}
