package com.bodybattery.wear

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView

/**
 * Asks for confirmation of an action that cannot be undone.
 *
 * The platform dialog is deliberately not used: on a round watch it fills the
 * square window and the disc cuts the title and the corners of its buttons. The
 * card below is inset, keeps the two choices in the same order everywhere, and
 * is dismissible by tapping outside.
 */
fun confirmOnWatch(
    context: Context,
    title: Int,
    message: Int,
    action: Int,
    onConfirm: () -> Unit,
) {
    val view = LayoutInflater.from(context).inflate(R.layout.dialog_confirm, null)
    val dialog = Dialog(context)
    dialog.setContentView(view)
    dialog.setCanceledOnTouchOutside(true)

    view.findViewById<TextView>(R.id.dialog_titre).setText(title)
    view.findViewById<TextView>(R.id.dialog_message).setText(message)
    view.findViewById<Button>(R.id.dialog_annuler).setOnClickListener { dialog.dismiss() }
    view.findViewById<Button>(R.id.dialog_action).apply {
        setText(action)
        setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
    }

    dialog.show()
    dialog.window?.apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
}