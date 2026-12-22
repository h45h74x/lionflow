package no.lionflow.app.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SecureBtStorageTest {
    @Test fun backupLeavesOutTheBluetoothStore() {
        org.junit.Assert.assertTrue(SecureBtStorage.FILE + ".xml" in no.lionflow.app.model.Backup.skipPrefs)
    }

    @Test fun fileDiffersFromMainStore() {
        assertEquals("lf_bluetooth", SecureBtStorage.FILE)
        assertNotEquals("lf_secure", SecureBtStorage.FILE)
    }
}
