package com.absreader.trackers.hardcover

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.absreader.di.ApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Receives `absreader://oauth/hardcover?...` after the user approves access in the browser. */
@AndroidEntryPoint
class OAuthRedirectActivity : ComponentActivity() {
    @Inject lateinit var hardcover: HardcoverTracker
    @Inject @ApplicationScope lateinit var scope: CoroutineScope

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        // Recreated after rotation: the first instance already handled the redirect.
        if (uri == null || savedInstanceState != null) {
            finish()
            return
        }
        val app = applicationContext
        // The token exchange runs in the app scope: this activity is finished right away (and is
        // noHistory), and cancelling the exchange would lose the one-time code.
        scope.launch {
            val message = runCatching { hardcover.completeSignIn(uri) }
                .fold({ "Hardcover connected" }, { it.message ?: "Hardcover sign-in failed." })
            withContext(Dispatchers.Main) { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
        }
        // Back to the app (Settings), above the browser tab.
        packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?.let(::startActivity)
        finish()
    }
}
