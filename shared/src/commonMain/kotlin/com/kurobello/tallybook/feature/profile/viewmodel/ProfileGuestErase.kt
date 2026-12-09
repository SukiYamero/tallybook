package com.kurobello.tallybook.feature.profile.viewmodel

/** Whether Profile offers the guest erase; a session that is not the guest's has none. */
internal data class ProfileGuestErase(val isOffered: Boolean = false)
