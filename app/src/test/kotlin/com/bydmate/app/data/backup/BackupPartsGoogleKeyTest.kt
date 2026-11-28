package com.bydmate.app.data.backup

import com.bydmate.app.data.repository.SettingsRepository
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPartsGoogleKeyTest {

    // The settings part is "every key not listed elsewhere": a secret missing from the keys
    // list would silently travel with the ordinary settings a user may share.
    @Test fun `the Google API key travels only with the keys part`() {
        val key = SettingsRepository.KEY_GOOGLE_API_KEY
        assertTrue(key in BackupParts.KEYS_SETTINGS_KEYS)
        assertTrue(key in BackupParts.settingsKeyFilter(BackupPart.KEYS).second)
        // Listed among the excluded keys of the settings part's NOT IN filter.
        assertTrue(key in BackupParts.settingsKeyFilter(BackupPart.SETTINGS).second)
    }

    @Test fun `a legacy z_ai key in an old backup is still restored so the migration can move it`() {
        assertTrue(SettingsRepository.KEY_ZAI_API_KEY in BackupParts.KEYS_SETTINGS_KEYS)
    }
}
