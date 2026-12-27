package it.mato.livebus

import android.content.Intent
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController

/**
 * Opens the app's screen in a test and closes it afterwards. A screen left open keeps its map, city and
 * timetables in memory for the rest of the run, and a few dozen of them fill the test worker.
 */
class Screens : ExternalResource() {
    private val opened = mutableListOf<ActivityController<MainActivity>>()

    fun build(intent: Intent? = null): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java, intent).also { opened += it }

    override fun after() = opened.forEach { it.close() }
}
