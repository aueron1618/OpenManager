package me.zhanghai.android.files.settings

import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatEditText
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.R

class ArchivePasswordManagerDialogFragment : AppCompatDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val padding = (24 * resources.displayMetrics.density).toInt()
        val input = AppCompatEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            maxLines = 10
            isSaveEnabled = false
            setText(ArchivePasswordStore.list(context).joinToString("\n"))
            transformationMethod = PasswordTransformationMethod.getInstance()
            contentDescription = getString(R.string.om_archive_password_manager_title)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            addView(TextView(context).apply {
                setText(R.string.om_archive_password_manager_message)
            })
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(AppCompatCheckBox(context).apply {
                setText(R.string.om_archive_password_manager_show)
                setOnCheckedChangeListener { _, checked ->
                    val selection = input.selectionStart
                    input.transformationMethod = if (checked) null else
                        PasswordTransformationMethod.getInstance()
                    input.setSelection(selection.coerceAtLeast(0))
                }
            })
        }
        return MaterialAlertDialogBuilder(context)
            .setTitle(R.string.om_archive_password_manager_title)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        try {
                            ArchivePasswordStore.save(context, input.text.toString())
                            dismiss()
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.om_archive_password_manager_save_error,
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
    }
}
