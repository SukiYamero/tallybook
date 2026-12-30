package com.kurobello.tallybook.core.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.lifecycle.defaultViewModelCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.navigation3.ViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator

@Composable
internal fun rememberPrimaryNavigation(
    start: Destination,
    hasDevelopmentTools: Boolean,
): MutableState<PrimaryNavigationState> {
  val navigation =
      rememberSerializable(stateSerializer = PrimaryNavigationState.serializer()) {
        mutableStateOf(initialPrimaryNavigation(start))
      }
  return remember(navigation, hasDevelopmentTools) {
    if (!hasDevelopmentTools) navigation.value = navigation.value.withoutDevelopmentTools()
    navigation
  }
}

@Composable
internal fun rememberPrimaryEntries(
    navigation: PrimaryNavigationState,
    entryProvider: (Destination) -> NavEntry<Destination>,
): List<NavEntry<Destination>> {
  val parent = requireNotNull(LocalViewModelStoreOwner.current)
  // Activity Intent extras contain copied Bundles, so retain extras for this owner's lifetime.
  val extras = remember(parent) { parent.defaultViewModelCreationExtras }
  val provider = rememberViewModelStoreProvider(parent = parent, defaultCreationExtras = extras)
  val viewModelDecorator =
      remember(provider) { ViewModelStoreNavEntryDecorator<Destination>(provider) }
  val latestProvider = rememberUpdatedState(entryProvider)
  return rememberDecoratedNavEntries(
      backStack = navigation.retainedKeys,
      entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), viewModelDecorator),
      entryProvider = { destination ->
        // Navigation3 caches entries by back stack, so retained content must read current inputs.
        NavEntry(navEntry = latestProvider.value(destination)) { key ->
          latestProvider.value(key).Content()
        }
      },
  )
}
