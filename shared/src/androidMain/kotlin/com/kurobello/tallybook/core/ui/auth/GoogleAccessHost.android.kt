package com.kurobello.tallybook.core.ui.auth

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.kurobello.tallybook.core.data.auth.AndroidGoogleAccessClient
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import org.koin.compose.koinInject

@Composable
internal actual fun GoogleAccessHost() {
  val client = koinInject<GoogleAccessClient>() as? AndroidGoogleAccessClient ?: return
  val activity = LocalActivity.current as? ComponentActivity ?: return
  val launcher =
      rememberLauncherForActivityResult(
          ActivityResultContracts.StartIntentSenderForResult(),
          client::onAuthorizationResult,
      )
  DisposableEffect(client, activity, launcher) {
    client.attach(activity, launcher::launch)
    onDispose { client.detach(activity) }
  }
}
