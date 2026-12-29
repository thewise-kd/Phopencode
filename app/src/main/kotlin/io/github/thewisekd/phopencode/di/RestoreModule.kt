package io.github.thewisekd.phopencode.di

import io.github.thewisekd.phopencode.connection.DisconnectRecord
import io.github.thewisekd.phopencode.connection.FileDisconnectRecord
import io.github.thewisekd.phopencode.connection.RestoreConnection
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionManager
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * The restore of a connection after Android ended the process (P15.16): one per process, on the
 * app's [ConnectionManager], its saved profiles, the record of a disconnect in the no-backup
 * directory and the app scope. MainActivity uses it.
 */
val restoreModule: Module = module {
    single<DisconnectRecord> { FileDisconnectRecord(androidContext().noBackupFilesDir) }
    single {
        val manager = get<ConnectionManager>()
        RestoreConnection(
            state = manager.state,
            connect = manager::connect,
            disconnect = manager::stopForCleanup,
            profiles = get(),
            record = get(),
            scope = get<AppScope>().scope,
        )
    }
}
