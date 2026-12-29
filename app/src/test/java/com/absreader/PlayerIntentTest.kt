package com.absreader

import android.app.Application
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** MainActivity is exported for the launcher: only the app's own player intents may open or start a book. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PlayerIntentTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun `the widget's own intents open and play the book`() {
        assertEquals(MainActivity.PlayerRequest("li_1", play = true), MainActivity.readPlayerIntent(context, MainActivity.playerIntent(context, "li_1", play = true)))
        assertEquals(MainActivity.PlayerRequest("li_2", play = false), MainActivity.readPlayerIntent(context, MainActivity.playerIntent(context, "li_2", play = false)))
    }

    @Test fun `another app's intent with the same extras is ignored`() {
        val own = MainActivity.playerIntent(context, "li_1", play = true)
        // Same extras as the widget's, without the token another app can't know.
        val forged = Intent(context, MainActivity::class.java)
            .putExtra("com.absreader.extra.PLAYER_ITEM", "li_1")
            .putExtra("com.absreader.extra.PLAY", true)
        assertNull(MainActivity.readPlayerIntent(context, forged))
        forged.putExtra("com.absreader.extra.PLAYER_TOKEN", "guess")
        assertNull(MainActivity.readPlayerIntent(context, forged))
        // The token stays the same from one intent to the next.
        assertEquals(
            own.getStringExtra("com.absreader.extra.PLAYER_TOKEN"),
            MainActivity.playerIntent(context, "li_3", play = false).getStringExtra("com.absreader.extra.PLAYER_TOKEN"),
        )
    }
}
