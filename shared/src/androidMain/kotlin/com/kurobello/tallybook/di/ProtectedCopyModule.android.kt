package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.sync.choice.AndroidProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

internal actual val protectedCopyModule: Module = module {
  single<ProtectedCopyStore> {
    AndroidProtectedCopyStore(
        directory = androidContext().noBackupFilesDir.resolve(ProtectedCopyName.DIRECTORY),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
    )
  }
}
