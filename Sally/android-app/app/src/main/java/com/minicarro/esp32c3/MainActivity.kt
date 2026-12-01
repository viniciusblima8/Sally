package com.minicarro.esp32c3

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.minicarro.esp32c3.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), BleCarManager.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bleManager: BleCarManager
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    // Estado independente de acelerador e direcao para curvas em movimento (multi-touch)
    private var throttleState = 0 // +1 = Frente, -1 = Tras, 0 = Parado
    private var steerState = 0    // -1 = Esquerda, +1 = Direita, 0 = Reto
    private var lastDriveCmd = "S"

    // Heartbeat a cada 250ms enquanto um botao estiver pressionado (alimenta watchdog de 1200ms do ESP32)
    private val driveHandler = Handler(Looper.getMainLooper())
    private val heartbeatIntervalMs = 250L
    private val driveHeartbeat = object : Runnable {
        override fun run() {
            if (lastDriveCmd != "S" && bleManager.currentState == BleCarManager.ConnectionState.CONNECTED) {
                bleManager.sendCommand(lastDriveCmd, silentLog = true)
                driveHandler.postDelayed(this, heartbeatIntervalMs)
            }
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val allGranted = results.values.all { it }
            if (allGranted) {
                ensureBluetoothEnabledAndConnect()
            } else {
                appendLog("Permissões Bluetooth negadas. Autorize nas configurações do app.")
            }
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (bleManager.bluetoothAdapter?.isEnabled == true) {
                bleManager.startScanAndConnect()
            } else {
                appendLog("Bluetooth não foi ativado.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val basePad = (14 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                bars.left + basePad,
                bars.top + basePad,
                bars.right + basePad,
                bars.bottom + basePad
            )
            insets
        }

        bleManager = BleCarManager(this, this)

        setupHeader()
        setupDriveButtons()

        binding.btnClearLog.setOnClickListener {
            binding.txtLog.text = ""
        }
    }

    override fun onPause() {
        stopAllMovement(sendStop = true)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            stopAllMovement(sendStop = true)
        }
    }

    override fun onDestroy() {
        stopAllMovement(sendStop = true)
        bleManager.disconnect()
        super.onDestroy()
    }

    private fun setupHeader() {
        binding.btnConnect.setOnClickListener {
            if (bleManager.currentState == BleCarManager.ConnectionState.DISCONNECTED) {
                checkPermissionsAndConnect()
            } else {
                stopAllMovement(sendStop = true)
                bleManager.disconnect()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDriveButtons() {
        bindThrottleButton(binding.btnForward, +1)
        bindThrottleButton(binding.btnBackward, -1)
        bindSteerButton(binding.btnLeft, -1)
        bindSteerButton(binding.btnRight, +1)

        binding.btnStop.setOnClickListener {
            stopAllMovement(sendStop = true)
        }
    }

    private fun stopAllMovement(sendStop: Boolean) {
        driveHandler.removeCallbacks(driveHeartbeat)
        throttleState = 0
        steerState = 0
        val wasMoving = lastDriveCmd != "S"
        lastDriveCmd = "S"
        binding.txtDriveState.text = "PARADO"
        setButtonActiveStyle(binding.btnForward, false)
        setButtonActiveStyle(binding.btnBackward, false)
        setButtonActiveStyle(binding.btnLeft, false)
        setButtonActiveStyle(binding.btnRight, false)
        if (sendStop && (wasMoving || bleManager.currentState == BleCarManager.ConnectionState.CONNECTED)) {
            bleManager.sendCommand("S")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindThrottleButton(button: MaterialButton, value: Int) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    throttleState = value
                    applyDriveState()
                    true
                }
                MotionEvent.ACTION_MOVE -> true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (throttleState == value) {
                        throttleState = 0
                        applyDriveState()
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindSteerButton(button: MaterialButton, value: Int) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    steerState = value
                    applyDriveState()
                    true
                }
                MotionEvent.ACTION_MOVE -> true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (steerState == value) {
                        steerState = 0
                        applyDriveState()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun applyDriveState(forceSend: Boolean = false) {
        val (cmd, label) = when {
            throttleState > 0 && steerState < 0 -> "FL" to "FRENTE + ESQUERDA"
            throttleState > 0 && steerState > 0 -> "FR" to "FRENTE + DIREITA"
            throttleState > 0                   -> "F"  to "FRENTE"
            throttleState < 0 && steerState < 0 -> "BL" to "TRÁS + ESQUERDA"
            throttleState < 0 && steerState > 0 -> "BR" to "TRÁS + DIREITA"
            throttleState < 0                   -> "B"  to "TRÁS"
            steerState < 0                      -> "L"  to "ESQUERDA"
            steerState > 0                      -> "R"  to "DIREITA"
            else                                -> "S"  to "PARADO"
        }

        binding.txtDriveState.text = label
        setButtonActiveStyle(binding.btnForward, throttleState > 0)
        setButtonActiveStyle(binding.btnBackward, throttleState < 0)
        setButtonActiveStyle(binding.btnLeft, steerState < 0)
        setButtonActiveStyle(binding.btnRight, steerState > 0)

        driveHandler.removeCallbacks(driveHeartbeat)
        if (forceSend || cmd != lastDriveCmd) {
            lastDriveCmd = cmd
            bleManager.sendCommand(cmd)
        }
        if (cmd != "S" && bleManager.currentState == BleCarManager.ConnectionState.CONNECTED) {
            driveHandler.postDelayed(driveHeartbeat, heartbeatIntervalMs)
        }
    }

    private fun setButtonActiveStyle(button: MaterialButton, active: Boolean) {
        val bgColor = ContextCompat.getColor(
            this,
            if (active) R.color.accent_dark else R.color.surface_elevated
        )
        val strokeColor = ContextCompat.getColor(
            this,
            if (active) R.color.accent else R.color.stroke_dark
        )
        button.backgroundTintList = ColorStateList.valueOf(bgColor)
        button.strokeColor = ColorStateList.valueOf(strokeColor)
    }

    private fun requiredBlePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun checkPermissionsAndConnect() {
        val missing = requiredBlePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            ensureBluetoothEnabledAndConnect()
        }
    }

    private fun ensureBluetoothEnabledAndConnect() {
        val adapter = bleManager.bluetoothAdapter
        if (adapter == null) {
            appendLog("Este celular não possui Bluetooth.")
            return
        }
        if (!adapter.isEnabled) {
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        bleManager.startScanAndConnect()
    }

    // ===================== CALLBACKS BLE =====================
    override fun onStateChanged(state: BleCarManager.ConnectionState, message: String) {
        binding.txtStatus.text = message

        val dotColor = when (state) {
            BleCarManager.ConnectionState.CONNECTED -> R.color.success
            BleCarManager.ConnectionState.SCANNING,
            BleCarManager.ConnectionState.CONNECTING -> R.color.warning
            BleCarManager.ConnectionState.DISCONNECTED -> R.color.danger
        }
        (binding.statusDot.background as? GradientDrawable)?.setColor(
            ContextCompat.getColor(this, dotColor)
        )

        if (state == BleCarManager.ConnectionState.DISCONNECTED) {
            stopAllMovement(sendStop = false)
            binding.btnConnect.text = getString(R.string.btn_connect)
            binding.btnConnect.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.accent)
            )
            binding.btnConnect.setTextColor(ContextCompat.getColor(this, R.color.accent_on))
        } else {
            binding.btnConnect.text = getString(R.string.btn_disconnect)
            binding.btnConnect.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.danger)
            )
            binding.btnConnect.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
    }

    override fun onMessageReceived(message: String) {
        appendLog("Sally: $message")
    }

    override fun onLog(message: String) {
        appendLog(message)
    }

    private fun appendLog(line: String) {
        val stamp = timeFormat.format(Date())
        binding.txtLog.append("[$stamp] $line\n")
        binding.logScroll.post {
            binding.logScroll.fullScroll(View.FOCUS_DOWN)
        }
    }
}
