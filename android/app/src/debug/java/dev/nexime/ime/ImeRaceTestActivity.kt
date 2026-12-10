package dev.nexime.ime

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout

class ImeRaceTestActivity : Activity() {
    lateinit var fieldA: EditText
        private set
    lateinit var fieldB: EditText
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fieldA = createEditor("Field A")
        fieldB = createEditor("Field B")
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(fieldA)
            addView(fieldB)
        })
        fieldA.requestFocus()
    }

    private fun createEditor(label: String) = EditText(this).apply {
        id = View.generateViewId()
        hint = label
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT
    }
}
