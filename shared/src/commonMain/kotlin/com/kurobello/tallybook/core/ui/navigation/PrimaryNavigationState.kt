package com.kurobello.tallybook.core.ui.navigation

import kotlinx.serialization.Serializable

/**
 * [secondary] is the one surface pushed over [selected] with the bottom bar hidden; Back closes it
 * before any primary rule applies.
 */
@Serializable
internal data class PrimaryNavigationState(
    val selected: Destination = Home,
    val historyVisited: Boolean = false,
    val secondary: Destination? = null,
    val searchVisited: Boolean = false,
    val profileVisited: Boolean = false,
    val statisticsVisited: Boolean = false,
) {
  init {
    require(selected in primaryDestinations)
    require(selected != History || historyVisited)
    require(selected != Search || searchVisited)
    require(selected != Profile || profileVisited)
    require(selected != Statistics || statisticsVisited)
    require(secondary == null || secondary.opensOver(selected))
  }

  val retainedKeys: List<Destination>
    get() = buildList {
      add(Home)
      if (historyVisited) add(History)
      if (searchVisited) add(Search)
      if (statisticsVisited) add(Statistics)
      if (profileVisited) add(Profile)
      secondary?.let(::add)
    }

  val displayedKeys: List<Destination>
    get() = buildList {
      add(Home)
      if (selected != Home) add(selected)
      secondary?.let(::add)
    }

  fun select(destination: Destination): PrimaryNavigationState =
      when {
        destination !in primaryDestinations -> this
        destination == selected && secondary == null -> this
        else ->
            copy(
                selected = destination,
                historyVisited = historyVisited || destination == History,
                searchVisited = searchVisited || destination == Search,
                profileVisited = profileVisited || destination == Profile,
                statisticsVisited = statisticsVisited || destination == Statistics,
                secondary = null,
            )
      }

  fun openSecondary(destination: Destination): PrimaryNavigationState =
      if (secondary == null && destination.opensOver(selected)) copy(secondary = destination)
      else this

  /**
   * Shows [destination] from wherever the shell stands, for intents raised outside any screen (a
   * snackbar action): it replaces an open secondary and falls back to Home when the selected
   * primary cannot hold it.
   */
  fun showSecondary(destination: Destination): PrimaryNavigationState =
      when {
        secondary == destination -> this
        destination.opensOver(selected) -> copy(secondary = destination)
        destination.opensOver(Home) -> copy(selected = Home, secondary = destination)
        else -> this
      }

  /** A restored snapshot may hold a tool that this build cannot show. */
  fun withoutDevelopmentTools(): PrimaryNavigationState =
      if (secondary == UiCatalog || secondary == SyncTools) copy(secondary = null) else this

  fun back(): PrimaryNavigationState =
      when {
        secondary != null -> copy(secondary = null)
        selected != Home -> copy(selected = Home)
        else -> this
      }
}

private val primaryDestinations: Set<Destination> =
    setOf(Home, History, Search, Statistics, Profile)

private fun Destination.opensOver(primary: Destination): Boolean =
    when (this) {
      UiCatalog,
      SyncTools -> true
      Categories,
      Tags,
      GoogleLink -> primary == Profile
      Accounts,
      Recurrentes,
      Presupuestos -> primary == Home || primary == Profile
      Home,
      History,
      Search,
      Statistics,
      Profile -> false
    }

internal fun initialPrimaryNavigation(start: Destination): PrimaryNavigationState =
    when (start) {
      Home -> PrimaryNavigationState()
      History -> PrimaryNavigationState(History, historyVisited = true)
      Search -> PrimaryNavigationState(Search, searchVisited = true)
      Statistics -> PrimaryNavigationState(Statistics, statisticsVisited = true)
      Profile -> PrimaryNavigationState(Profile, profileVisited = true)
      UiCatalog,
      SyncTools -> PrimaryNavigationState(secondary = start)
      Categories,
      Tags,
      GoogleLink,
      Accounts,
      Recurrentes,
      Presupuestos -> PrimaryNavigationState(Profile, profileVisited = true, secondary = start)
    }
