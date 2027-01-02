/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.util.dpToDimensionPixelSize

/**
 * Keeps a dialog with a text field right above the keyboard while there is one, so that as much of
 * it as possible is seen (TG #1302), and in the middle of the screen, as any other dialog, when
 * there is none.
 *
 * Only the keyboard decides, never where the dialog is, so moving it cannot move it again.
 */
class KeyboardDialogPosition private constructor(
    private val dialog: Dialog,
    activity: Activity
) {
    private val decorView: View = dialog.window!!.decorView
    private val activityDecorView: View = activity.window.decorView
    private val minKeyboardHeight = activity.dpToDimensionPixelSize(MIN_KEYBOARD_HEIGHT_DP)

    private val updateRunnable = Runnable {
        // If it is moved now, this runs again once it has.
        if (!update()) {
            syncLocation()
        }
    }

    /** Whether the window may have been moved since it last asked where it is. */
    private var isLocationStale = false
    private var lastInsets: WindowInsetsCompat? = null

    /**
     * The dialog came up in the middle and then went down to the keyboard. While the keyboard is on
     * its way the dialog cannot be seen, so that it appears where it stays.
     */
    private var isWaitingForKeyboard = false

    private var waitStartMillis = 0L
    private var waitMaxMillis = KEYBOARD_WAIT_MILLIS
    private var floatingMillis = 0L
    private var keyboardMillis = -KEYBOARD_GONE_MILLIS
    private var bottomTop = 0
    private var lastTop = 0
    private var lastMoveMillis = 0L

    /** Looks at the window until it is where it will stay, and lets it be seen then. */
    private val appearRunnable: Runnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val top = IntArray(2).also { decorView.getLocationOnScreen(it) }[1]
            if (top != lastTop) {
                lastTop = top
                lastMoveMillis = now
            }
            if (isWaitingForKeyboard) {
                if (waitStartMillis == 0L) waitStartMillis = now
                // It waits at the bottom of the screen, and only the keyboard takes it up from there.
                bottomTop = maxOf(bottomTop, top)
                val isMovedUp = bottomTop - top >= minKeyboardHeight / 2
                // At first the height of any keyboard may not be known.
                if (isMovedUp || !isKeyboardFloating()) floatingMillis = now
                val isFloating = now - floatingMillis >=
                    if (wasKeyboardFloating) NO_KEYBOARD_WAIT_MILLIS else FLOATING_KEYBOARD_MILLIS
                // Since Android 11 the keyboard itself tells, and it may do it a little later.
                val hasKeyboard = isKeyboardShown() ||
                    (isMovedUp && Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
                if (hasKeyboard || isFloating) wasKeyboardFloating = !hasKeyboard
                // The window goes up some time before that, and then the keyboard is certain.
                val maxMillis = if (isMovedUp) maxOf(waitMaxMillis, MOVED_UP_WAIT_MILLIS) else waitMaxMillis
                if (hasKeyboard || isFloating || now - waitStartMillis >= maxMillis) {
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "seen after ${now - waitStartMillis} ms: keyboard=$hasKeyboard floating=$isFloating up=$isMovedUp")
                    }
                    isWaitingForKeyboard = false
                    waitStartMillis = now
                    lastMoveMillis = now
                    update()
                }
                decorView.postDelayed(this, LOOK_INTERVAL_MILLIS)
            } else if (now - lastMoveMillis < SETTLE_MILLIS && now - waitStartMillis < SETTLE_MAX_MILLIS) {
                decorView.postDelayed(this, LOOK_INTERVAL_MILLIS)
            } else {
                decorView.animate().alpha(1f).setDuration(APPEAR_DURATION_MILLIS).start()
            }
        }
    }

    /** Whether the dialog was put above the keyboard the last time that something changed. */
    var isAboveKeyboard = false
        private set

    /** Whether the dialog has been moved. */
    private fun update(): Boolean {
        val now = SystemClock.uptimeMillis()
        val isShown = isKeyboardShown()
        if (isShown) {
            keyboardMillis = now
        } else if (now - keyboardMillis < KEYBOARD_GONE_MILLIS) {
            // While it starts, Android 11 says that it is there, that it is not, and that it is again.
            updateAgainLater()
            return false
        }
        isAboveKeyboard = isShown
        // Until Android 10 nobody tells when the keyboard leaves, and the dialog would stay at the
        // bottom. In the middle, the system itself keeps it in the room above the keyboard.
        val isAtBottom = isAboveKeyboard && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val gravity = if (isAtBottom || isWaitingForKeyboard) {
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        } else {
            Gravity.CENTER
        }
        val window = dialog.window ?: return false
        if (window.attributes.gravity == gravity) {
            return false
        }
        window.setGravity(gravity)
        isLocationStale = true
        lastMoveMillis = SystemClock.uptimeMillis()
        updateAgainLater()
        return true
    }

    private fun updateAgainLater() {
        decorView.removeCallbacks(updateRunnable)
        decorView.postDelayed(updateRunnable, UPDATE_AGAIN_DELAY_MILLIS)
    }

    /**
     * Android 11 leaves the views of a window that was moved together with the keyboard with their
     * old location on the screen, the one that accessibility services are given: a tap on OK of
     * theirs would be on another button. Setting the attributes again makes the window ask for it.
     */
    private fun syncLocation() {
        if (!isLocationStale || !dialog.isShowing) {
            return
        }
        isLocationStale = false
        dialog.window?.let { it.attributes = it.attributes }
    }

    /**
     * A floating keyboard, or only the bar that goes with a hardware one, leaves the screen free:
     * the dialog would be at the bottom of it for nothing.
     */
    private fun isKeyboardShown(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ime = WindowInsetsCompat.Type.ime()
            if (ViewCompat.getRootWindowInsets(decorView)?.isVisible(ime) != true) {
                return false
            }
            // The dialog is laid out above the keyboard, so its own inset is always 0: the window
            // behind it knows the height.
            val behind = ViewCompat.getRootWindowInsets(activityDecorView)
            return behind == null || !behind.isVisible(ime) ||
                behind.getInsets(ime).bottom >= minKeyboardHeight
        }
        // These versions have no inset for the keyboard, and the one that WindowInsetsCompat works
        // out is 0 as well in a window that does not reach the bottom of the screen. What they do
        // tell is the area where a window that is resized for the keyboard can be.
        val visibleFrame = Rect().also { decorView.getWindowVisibleDisplayFrame(it) }
        val location = IntArray(2).also { activityDecorView.getLocationOnScreen(it) }
        val bottom = location[1] + activityDecorView.height
        return bottom - visibleFrame.bottom >= minKeyboardHeight
    }

    /** There is a hardware keyboard, and the one on the screen does not come up with it. */
    private fun isHardwareKeyboardAlone(): Boolean {
        val configuration = decorView.resources.configuration
        return configuration.keyboard != Configuration.KEYBOARD_NOKEYS &&
            configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO &&
            Settings.Secure.getInt(
                decorView.context.contentResolver, "show_ime_with_hard_keyboard", 0
            ) == 0
    }

    /** It is on the screen and leaves it free, so the dialog does not have to wait. */
    private fun isKeyboardFloating(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false
        }
        val ime = WindowInsetsCompat.Type.ime()
        val behind = ViewCompat.getRootWindowInsets(activityDecorView)
        return behind != null && behind.isVisible(ime) &&
            behind.getInsets(ime).bottom < minKeyboardHeight
    }

    private fun start(showKeyboard: Boolean) {
        val window = dialog.window!!
        val state = if (showKeyboard) {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        } else {
            window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
        }
        window.setSoftInputMode(state or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        disableMoveAnimation(window)
        if (showKeyboard) {
            isWaitingForKeyboard = true
            window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            decorView.alpha = 0f
            if (isHardwareKeyboardAlone()) {
                waitMaxMillis = HARDWARE_KEYBOARD_WAIT_MILLIS
            }
            // It runs once the window is there.
            decorView.post(appearRunnable)
        }
        ViewCompat.setOnApplyWindowInsetsListener(decorView) { view, insets ->
            // Not for the same ones again, which asking for the location may bring.
            if (insets != lastInsets) {
                lastInsets = insets
                isLocationStale = true
                lastMoveMillis = SystemClock.uptimeMillis()
            }
            update()
            // The window behind may hear of the keyboard a little later.
            updateAgainLater()
            ViewCompat.onApplyWindowInsets(view, insets)
        }
        // Before Android 11 the keyboard only moves or resizes the window.
        decorView.viewTreeObserver.addOnGlobalLayoutListener { update() }
        if (showKeyboard) {
            showKeyboardOnceFocused()
        }
    }

    /** Android slides a window that changes its place, and this one seemed to fall. */
    private fun disableMoveAnimation(window: Window) {
        val attributes = window.attributes
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            attributes.setCanPlayMoveAnimation(false)
        } else {
            try {
                val field = WindowManager.LayoutParams::class.java.getField("privateFlags")
                field.setInt(attributes, field.getInt(attributes) or PRIVATE_FLAG_NO_MOVE_ANIMATION)
            } catch (_: Exception) {
                // It slides, as before.
            }
        }
        window.attributes = attributes
    }

    /**
     * The state of the window alone is not enough: on Android 10 the keyboard stays down in the
     * dialogs that are positioned here, as seen in Jump to path and Search.
     */
    private fun showKeyboardOnceFocused() {
        decorView.viewTreeObserver.addOnWindowFocusChangeListener(
            object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (!hasFocus) {
                        return
                    }
                    decorView.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                    decorView.postDelayed({ showKeyboard(SHOW_KEYBOARD_ATTEMPTS) }, SHOW_KEYBOARD_DELAY_MILLIS)
                }
            }
        )
    }

    /** It is refused until the keyboard knows the field, which takes a while if it was not running. */
    private fun showKeyboard(attempts: Int) {
        if (!dialog.isShowing) {
            return
        }
        val view = dialog.currentFocus?.takeIf { it.onCheckIsTextEditor() }
        val manager = decorView.context.getSystemService(InputMethodManager::class.java)
        if (view != null && manager?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT) == true) {
            return
        }
        if (view != null && attempts > 1 && isWaitingForKeyboard && !isKeyboardShown()) {
            decorView.postDelayed({ showKeyboard(attempts - 1) }, SHOW_KEYBOARD_DELAY_MILLIS)
        } else if (isWaitingForKeyboard && waitStartMillis != 0L &&
            (view == null || manager?.enabledInputMethodList.isNullOrEmpty())
        ) {
            // Unless the one that the window asked for is on its way.
            waitMaxMillis = minOf(
                waitMaxMillis, SystemClock.uptimeMillis() - waitStartMillis + NO_KEYBOARD_WAIT_MILLIS
            )
        }
    }

    companion object {
        private const val TAG = "OMKeyboard"

        /** More than a navigation bar and the bar of a keyboard, less than any keyboard. */
        private const val MIN_KEYBOARD_HEIGHT_DP = 100
        private const val UPDATE_AGAIN_DELAY_MILLIS = 300L
        private const val SHOW_KEYBOARD_DELAY_MILLIS = 100L
        private const val SHOW_KEYBOARD_ATTEMPTS = 8
        /** Less than [UPDATE_AGAIN_DELAY_MILLIS], that looks at it again. */
        private const val KEYBOARD_GONE_MILLIS = 250L
        private const val VERTICAL_INSET_DP = 8

        /** How long the keyboard may take to come up before the dialog appears without it. */
        private const val KEYBOARD_WAIT_MILLIS = 2000L
        private const val MOVED_UP_WAIT_MILLIS = 5000L
        private const val HARDWARE_KEYBOARD_WAIT_MILLIS = 600L
        private const val NO_KEYBOARD_WAIT_MILLIS = 300L
        private const val FLOATING_KEYBOARD_MILLIS = 1500L

        /** How it was the last time. A floating keyboard looks like one whose height is not known yet. */
        private var wasKeyboardFloating = false

        private const val LOOK_INTERVAL_MILLIS = 30L
        /** How long the dialog has to be still before it can be seen. */
        private const val SETTLE_MILLIS = 90L
        private const val SETTLE_MAX_MILLIS = 600L
        private const val APPEAR_DURATION_MILLIS = 120L

        /** Of WindowManager.LayoutParams, which has a method for it since Android 14. */
        private const val PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x00000040

        /** Takes away the 80dp of margin that would be left between the dialog and the keyboard. */
        fun prepare(builder: MaterialAlertDialogBuilder) {
            val inset = builder.context.dpToDimensionPixelSize(VERTICAL_INSET_DP)
            builder.setBackgroundInsetTop(inset).setBackgroundInsetBottom(inset)
        }

        /**
         * For a dialog that was created but not shown yet.
         *
         * @param showKeyboard whether the keyboard comes up with the dialog
         */
        fun attach(
            dialog: Dialog,
            activity: Activity,
            showKeyboard: Boolean = false
        ): KeyboardDialogPosition =
            KeyboardDialogPosition(dialog, activity).apply { start(showKeyboard) }
    }
}

/** [MaterialAlertDialogBuilder.create] for a dialog with a text field: see [KeyboardDialogPosition]. */
fun MaterialAlertDialogBuilder.createAboveKeyboard(
    activity: Activity,
    showKeyboard: Boolean = false
): AlertDialog {
    KeyboardDialogPosition.prepare(this)
    return create().also { KeyboardDialogPosition.attach(it, activity, showKeyboard) }
}
