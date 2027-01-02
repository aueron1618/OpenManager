/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.os.Build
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

    private val appearRunnable = Runnable {
        decorView.animate().alpha(1f).setDuration(APPEAR_DURATION_MILLIS).start()
    }

    private val stopWaitingRunnable = Runnable {
        if (isWaitingForKeyboard) {
            // There is no keyboard, or it is a floating one.
            isWaitingForKeyboard = false
            update()
            decorView.postDelayed(appearRunnable, SETTLE_DELAY_MILLIS)
        }
    }

    /** Whether the dialog was put above the keyboard the last time that something changed. */
    var isAboveKeyboard = false
        private set

    /** Whether the dialog has been moved. */
    private fun update(): Boolean {
        isAboveKeyboard = isKeyboardShown()
        if (isAboveKeyboard && isWaitingForKeyboard) {
            isWaitingForKeyboard = false
            decorView.removeCallbacks(stopWaitingRunnable)
            decorView.postDelayed(appearRunnable, SETTLE_DELAY_MILLIS)
        }
        val gravity = if (isAboveKeyboard || isWaitingForKeyboard) {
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
            // It counts from when the window is there.
            decorView.postDelayed(stopWaitingRunnable, KEYBOARD_WAIT_MILLIS)
        }
        ViewCompat.setOnApplyWindowInsetsListener(decorView) { view, insets ->
            // Not for the same ones again, which asking for the location may bring.
            if (insets != lastInsets) {
                lastInsets = insets
                isLocationStale = true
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
                    decorView.postDelayed({
                        val view = dialog.currentFocus
                        if (dialog.isShowing && view != null && view.onCheckIsTextEditor()) {
                            view.context.getSystemService(InputMethodManager::class.java)
                                ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                        }
                    }, SHOW_KEYBOARD_DELAY_MILLIS)
                }
            }
        )
    }

    companion object {
        /** More than a navigation bar and the bar of a keyboard, less than any keyboard. */
        private const val MIN_KEYBOARD_HEIGHT_DP = 100
        private const val UPDATE_AGAIN_DELAY_MILLIS = 300L
        private const val SHOW_KEYBOARD_DELAY_MILLIS = 100L
        private const val VERTICAL_INSET_DP = 8

        /** How long the keyboard may take to come up before the dialog appears without it. */
        private const val KEYBOARD_WAIT_MILLIS = 600L
        /** For the window to be in its new place. */
        private const val SETTLE_DELAY_MILLIS = 50L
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
