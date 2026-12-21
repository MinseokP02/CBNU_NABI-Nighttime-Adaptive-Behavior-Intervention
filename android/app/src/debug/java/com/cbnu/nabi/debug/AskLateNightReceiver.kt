package com.cbnu.nabi.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.cbnu.nabi.pet.PetService

/**
 * DEBUG ONLY. Makes the overlay cat ask its late-night question right now, whatever the time (the
 * real trigger is turning the screen on late at night, see pet/LateNight):
 *
 *     adb shell am broadcast -n com.cbnu.nabi/.debug.AskLateNightReceiver
 */
class AskLateNightReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PetService.askLateNight(context)
}
