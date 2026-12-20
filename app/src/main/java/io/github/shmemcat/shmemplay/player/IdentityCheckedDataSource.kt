package io.github.shmemcat.shmemplay.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.util.concurrent.atomic.AtomicBoolean

/** MediaStore can reuse IDs after a database rebuild. Do not play a different file under a saved URI. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class IdentityCheckedDataSource(
    private val context: Context,
    private val expected: QueueTrack,
    private val delegate: DataSource,
    private val verifiedForLoad: AtomicBoolean = AtomicBoolean(false),
) : DataSource by delegate {
    override fun open(dataSpec: DataSpec): Long {
        if (!verifiedForLoad.get()) {
            if (!MediaStoreIdentityVerifier.matches(context, expected)) {
                throw MediaIdentityMismatchException(
                    "The saved audio file is missing or its MediaStore identity changed.",
                )
            }
            verifiedForLoad.set(true)
        }
        return delegate.open(dataSpec)
    }
}
