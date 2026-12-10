package com.kurobello.tallybook.feature.profile.viewmodel

/**
 * Whether Profile offers the guest erase: only the guest session has it, and not while a record
 * holds the guest claim.
 */
internal data class ProfileGuestErase(val isOffered: Boolean = false)
