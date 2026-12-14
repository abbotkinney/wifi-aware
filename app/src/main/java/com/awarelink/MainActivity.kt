package com.awarelink

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.awarelink.core.AwareEngine

class MainActivity : Activity() {
    private lateinit var engine: AwareEngine
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var secret: EditText
    private lateinit var destination: EditText
    private lateinit var message: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = AwareEngine(this) { line ->
            runOnUiThread {
                status.text = engine.status + "\n" + engine.peerSummary()
                log.append(line + "\n")
            }
        }
        buildUi()
        status.text = engine.status
    }

    private fun buildUi() {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = "AWARE LINK"
            textSize = 28f
            setTextColor(0xFF153D34.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val subtitle = TextView(this).apply {
            text = "Decentralized · Stateful nodes · Multi-hop mesh"
            textSize = 13f
            setTextColor(0xFF52635E.toInt())
            setPadding(0, 4, 0, 16)
        }
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF146B59.toInt())
            setPadding(14, 14, 14, 14)
            setBackgroundColor(0xFFE5F1ED.toInt())
        }
        val secretLabel = TextView(this).apply {
            text = "Shared pairing secret (same on every participating phone; 8+ characters)"
            textSize = 13f
            setPadding(0, 18, 0, 6)
        }
        secret = EditText(this).apply {
            hint = "Pairing secret"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val start = Button(this).apply {
            text = "START DISCOVERY + MESH"
            setOnClickListener {
                if (secret.text.length < 8) {
                    Toast.makeText(this@MainActivity, "Use at least 8 characters.", Toast.LENGTH_LONG).show()
                } else if (hasPermissions()) {
                    engine.start(secret.text.toString())
                } else requestNearbyPermission()
            }
        }
        val stop = Button(this).apply {
            text = "STOP / RELEASE RADIO"
            setOnClickListener { engine.stop() }
        }
        val destinationLabel = TextView(this).apply {
            text = "Destination node ID (blank = broadcast)"
            textSize = 13f
            setPadding(0, 16, 0, 4)
        }
        destination = EditText(this).apply {
            hint = "32-character peer ID, or leave blank"
            setSingleLine(true)
        }
        message = EditText(this).apply {
            hint = "Message"
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val send = Button(this).apply {
            text = "SEND THROUGH MESH"
            setOnClickListener {
                val text = message.text.toString()
                val target = destination.text.toString().trim().ifEmpty { null }
                if (text.isBlank()) {
                    Toast.makeText(this@MainActivity, "Enter a message first.", Toast.LENGTH_SHORT).show()
                } else if (target != null && !target.matches(Regex("[0-9a-f]{32}"))) {
                    Toast.makeText(this@MainActivity, "Destination must be a 32-character node ID.", Toast.LENGTH_LONG).show()
                } else if (engine.sendText(target, text)) {
                    message.text.clear()
                }
            }
        }
        val logTitle = TextView(this).apply {
            text = "MESH EVENT LOG"
            textSize = 12f
            setPadding(0, 18, 0, 6)
            setTextColor(0xFF52635E.toInt())
        }
        log = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF25332F.toInt())
            setPadding(12, 12, 12, 12)
            setBackgroundColor(0xFFFFFFFF.toInt())
            text = "Waiting for operator action.\n"
        }
        val scroll = ScrollView(this).apply { addView(log) }

        listOf(title, subtitle, status, secretLabel, secret, start, stop,
            destinationLabel, destination, message, send, logTitle).forEach { outer.addView(it) }
        outer.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(outer)
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions(): Boolean =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun requestNearbyPermission() {
        requestPermissions(requiredPermissions(), REQUEST_NEARBY)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NEARBY &&
            grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            engine.start(secret.text.toString())
        } else {
            Toast.makeText(this, "Nearby permission is required for Wi-Fi Aware.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_NEARBY = 701
    }
}
