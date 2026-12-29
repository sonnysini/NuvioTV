package com.nuvio.tv.ui.components

import android.view.KeyEvent

/**
 * Fork (sonnysini): a long press on OK that opens another screen while the key is still down must
 * not reach that screen: its repeats and the final release would click the first item there (the
 * source list started the first source). Armed by the long press, cleared by the release.
 */
object ForkSelectKeyHold {
    @Volatile private var held = false

    fun arm() {
        held = true
    }

    /** True when [event] belongs to the held OK press and must be dropped. */
    fun consume(event: KeyEvent): Boolean {
        if (!held || !isSelect(event.keyCode)) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            // A fresh press: the release got lost somewhere, stop holding.
            held = false
            return false
        }
        if (event.action == KeyEvent.ACTION_UP) held = false
        return true
    }

    private fun isSelect(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            keyCode == KeyEvent.KEYCODE_BUTTON_A
}
