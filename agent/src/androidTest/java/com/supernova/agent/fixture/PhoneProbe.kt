package com.supernova.agent.fixture

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.Button

/** No network, storage or external effects. A full-screen button changes its label on click. */
class PhoneProbe : Activity(), View.OnClickListener {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val button = Button(this)
        button.text = "First"
        button.setOnClickListener(this)
        setContentView(button)
    }

    override fun onClick(view: View?) {
        if (view is Button) view.text = "Second"
    }
}
