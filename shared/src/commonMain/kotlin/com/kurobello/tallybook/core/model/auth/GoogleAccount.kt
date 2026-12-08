package com.kurobello.tallybook.core.model.auth

/** [subject] is Google's stable account ID; the email can change and never identifies an owner. */
data class GoogleAccount(val subject: String, val email: String, val displayName: String?)
