package io.github.shmemcat.shmemplay.settings

import android.content.Context
import androidx.core.content.edit

class LibraryFolderSettings(context: Context) {
    private val preferences = context.getSharedPreferences("library-folders-v1", Context.MODE_PRIVATE)

    fun load(): Set<String>? = if (preferences.getBoolean(CONFIGURED, false)) {
        preferences.getStringSet(FOLDERS, emptySet())?.toSet().orEmpty()
    } else {
        null
    }

    fun save(folders: Set<String>) {
        preferences.edit {
            putBoolean(CONFIGURED, true)
            putStringSet(FOLDERS, folders)
        }
    }

    fun clear() {
        preferences.edit {
            putBoolean(CONFIGURED, false)
            remove(FOLDERS)
        }
    }

    private companion object {
        const val CONFIGURED = "configured"
        const val FOLDERS = "folders"
    }
}
