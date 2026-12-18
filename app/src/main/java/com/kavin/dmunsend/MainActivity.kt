package com.kavin.dmunsend

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var report: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        col.addView(TextView(this).apply {
            text = "DM Unsend Helper"
            textSize = 22f
        })
        col.addView(TextView(this).apply {
            textSize = 15f
            setPadding(0, pad, 0, pad)
            text = "1. Turn the service on: tap the button, open DM Unsend Helper and switch it on. " +
                "On Android 13+ you may first need App info \u2192 \u22EE \u2192 Allow restricted settings.\n\n" +
                "2. Open the Instagram chat you want to clean up. A small bar appears at the top of the screen.\n\n" +
                "3. Press Start. It unsends your own messages (not theirs), one at a time with a pause between each, " +
                "and checks that each one actually disappeared. Stop ends the run; \u2715 turns the service off.\n\n" +
                "It stops by itself after $LIMIT_TEXT or if Unsend stops working.\n\n" +
                "This automates Instagram's screen, which Instagram's terms don't allow. " +
                "Use it on your own account at your own risk."
        })
        col.addView(Button(this).apply {
            text = "Open Accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        col.addView(TextView(this).apply {
            text = "\nLast run"
            textSize = 16f
        })
        report = TextView(this).apply { textSize = 14f }
        col.addView(report)
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        report.text = getSharedPreferences("dm", MODE_PRIVATE).getString("last_report", "No run yet.")
    }

    private companion object {
        const val LIMIT_TEXT = "40 unsends per run (100 per day)"
    }
}
