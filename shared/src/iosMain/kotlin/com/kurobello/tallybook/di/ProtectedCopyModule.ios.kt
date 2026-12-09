package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.sync.choice.IosProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import org.koin.core.module.Module
import org.koin.dsl.module

internal actual val protectedCopyModule: Module = module {
  single<ProtectedCopyStore> { IosProtectedCopyStore() }
}
