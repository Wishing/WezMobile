package com.wishing.wezmobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshKeyStoreTest {
    @Test
    fun filtersOutPubSidecarFilesFromPrivateKeyLists() {
        assertTrue(SshKeyStore.isPrivateKeyFileName("id_ed25519"))
        assertTrue(SshKeyStore.isPrivateKeyFileName("work_rsa.pem"))
        assertTrue(SshKeyStore.isPrivateKeyFileName("my.key"))
        assertFalse(SshKeyStore.isPrivateKeyFileName("id_ed25519.pub"))
        assertFalse(SshKeyStore.isPrivateKeyFileName("id_rsa.PUB"))
        assertFalse(SshKeyStore.isPrivateKeyFileName(""))
        assertFalse(SshKeyStore.isPrivateKeyFileName("   "))
    }
}
