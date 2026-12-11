package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Composable
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.google_access_error_busy
import tallybook.shared.generated.resources.google_access_error_cancelled
import tallybook.shared.generated.resources.google_access_error_cleanup_pending
import tallybook.shared.generated.resources.google_access_error_config_missing
import tallybook.shared.generated.resources.google_access_error_consent_required
import tallybook.shared.generated.resources.google_access_error_identity_mismatch
import tallybook.shared.generated.resources.google_access_error_invalid_response
import tallybook.shared.generated.resources.google_access_error_local_storage
import tallybook.shared.generated.resources.google_access_error_network
import tallybook.shared.generated.resources.google_access_error_permission_denied
import tallybook.shared.generated.resources.google_access_error_rate_limited
import tallybook.shared.generated.resources.google_access_error_remote_failure
import tallybook.shared.generated.resources.google_access_error_unauthorized
import tallybook.shared.generated.resources.google_access_error_unavailable
import tallybook.shared.generated.resources.sign_out_blocked_migration
import tallybook.shared.generated.resources.sign_out_blocked_migration_pending

@Composable
internal fun googleAccessErrorText(error: GoogleAccessError): String =
    stringResource(googleAccessErrorStrings.getValue(error))

internal val googleAccessErrorStrings: Map<GoogleAccessError, StringResource> =
    mapOf(
        GoogleAccessError.ConfigurationMissing to Res.string.google_access_error_config_missing,
        GoogleAccessError.Cancelled to Res.string.google_access_error_cancelled,
        GoogleAccessError.Busy to Res.string.google_access_error_busy,
        GoogleAccessError.Unavailable to Res.string.google_access_error_unavailable,
        GoogleAccessError.PermissionDenied to Res.string.google_access_error_permission_denied,
        GoogleAccessError.IdentityMismatch to Res.string.google_access_error_identity_mismatch,
        GoogleAccessError.InvalidResponse to Res.string.google_access_error_invalid_response,
        GoogleAccessError.Network to Res.string.google_access_error_network,
        GoogleAccessError.Unauthorized to Res.string.google_access_error_unauthorized,
        GoogleAccessError.RateLimited to Res.string.google_access_error_rate_limited,
        GoogleAccessError.RemoteFailure to Res.string.google_access_error_remote_failure,
        GoogleAccessError.CleanupPending to Res.string.google_access_error_cleanup_pending,
        GoogleAccessError.LocalStorage to Res.string.google_access_error_local_storage,
        GoogleAccessError.ConsentRequired to Res.string.google_access_error_consent_required,
        GoogleAccessError.MigrationPending to Res.string.sign_out_blocked_migration_pending,
        GoogleAccessError.MigrationPendingOffline to Res.string.sign_out_blocked_migration,
    )
