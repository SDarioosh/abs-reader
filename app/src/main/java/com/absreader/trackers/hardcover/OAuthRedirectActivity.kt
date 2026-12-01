package com.absreader.trackers.hardcover

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Receives `absreader://oauth/hardcover?...` after the user approves access in the browser. */
@AndroidEntryPoint
class OAuthRedirectActivity : ComponentActivity() {
    @Inject lateinit var hardcover: HardcoverTracker

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri == null) {
            finish()
            return
        }
        lifecycleScope.launch {
            val message = runCatching { hardcover.completeSignIn(uri) }
                .fold({ "Hardcover connected" }, { it.message ?: "Hardcover sign-in failed." })
            Toast.makeText(this@OAuthRedirectActivity, message, Toast.LENGTH_LONG).show()
            // Back to the app (Settings), above the browser tab.
            startActivity(
                packageManager.getLaunchIntentForPackage(packageName)
                    ?.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
        }
    }
}
