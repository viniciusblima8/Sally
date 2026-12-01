package com.minicarro.esp32c3

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class BleCarManager(
    private val context: Context,
    private val listener: Listener
) {
    enum class ConnectionState {
        DISCONNECTED,
        SCANNING,
        CONNECTING,
        CONNECTED
    }

    interface Listener {
        fun onStateChanged(state: ConnectionState, message: String)
        fun onMessageReceived(message: String)
        fun onLog(message: String)
    }

    companion object {
        const val DEVICE_NAME = "Sally"
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val CHAR_UUID_RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val CHAR_UUID_TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        private const val SCAN_TIMEOUT_MS = 10_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager.adapter

    private var scanner: BluetoothLeScanner? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    private data class QueuedCommand(val cmd: String, val silentLog: Boolean)

    private val writeQueue = ConcurrentLinkedQueue<QueuedCommand>()
    @Volatile
    private var isWriting = false

    private val writeWatchdogRunnable = Runnable {
        if (isWriting) {
            isWriting = false
            drainWriteQueue()
        }
    }

    @Volatile
    var currentState: ConnectionState = ConnectionState.DISCONNECTED
        private set

    private val scanTimeoutRunnable = Runnable {
        if (currentState == ConnectionState.SCANNING) {
            stopScan()
            updateState(ConnectionState.DISCONNECTED, "Sally não encontrada")
            postLog("Tempo esgotado. Verifique se a Sally está ligada.")
        }
    }

    @SuppressLint("MissingPermission")
    fun startScanAndConnect() {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            updateState(ConnectionState.DISCONNECTED, "Bluetooth desligado")
            postLog("Ative o Bluetooth do celular para conectar.")
            return
        }

        disconnect()
        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            updateState(ConnectionState.DISCONNECTED, "Scanner BLE indisponível")
            return
        }

        updateState(ConnectionState.SCANNING, "Procurando $DEVICE_NAME...")
        postLog("Escaneando BLE por $DEVICE_NAME...")

        val filters = listOf(
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build(),
            ScanFilter.Builder().setDeviceName(DEVICE_NAME).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
        scanner?.startScan(filters, settings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        mainHandler.removeCallbacks(writeWatchdogRunnable)
        writeQueue.clear()
        isWriting = false
        rxCharacteristic = null
        txCharacteristic = null

        bluetoothGatt?.let { gatt ->
            try {
                gatt.disconnect()
                gatt.close()
            } catch (_: Exception) {
            }
        }
        bluetoothGatt = null
        if (currentState != ConnectionState.DISCONNECTED) {
            updateState(ConnectionState.DISCONNECTED, "Desconectado")
        }
    }

    fun sendCommand(cmd: String, silentLog: Boolean = false) {
        if (currentState != ConnectionState.CONNECTED || rxCharacteristic == null) {
            if (!silentLog) postLog("Não conectado (ignorado: $cmd)")
            return
        }
        // Parada ("S") tem prioridade maxima: limpa qualquer movimento pendente na fila
        if (cmd == "S") {
            writeQueue.clear()
        } else if (writeQueue.size >= 2) {
            writeQueue.poll()
        }
        writeQueue.offer(QueuedCommand(cmd, silentLog))
        drainWriteQueue()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun drainWriteQueue() {
        if (isWriting) return
        val gatt = bluetoothGatt ?: return
        val rx = rxCharacteristic ?: return
        val item = writeQueue.poll() ?: return

        isWriting = true
        val payload = (item.cmd + "\n").toByteArray(StandardCharsets.UTF_8)
        val writeType =
            if ((rx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(rx, payload, writeType) ==
                android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            rx.writeType = writeType
            rx.value = payload
            gatt.writeCharacteristic(rx)
        }

        if (started) {
            mainHandler.removeCallbacks(writeWatchdogRunnable)
            mainHandler.postDelayed(writeWatchdogRunnable, 400L)
            if (!item.silentLog) postLog("TX: ${item.cmd}")
        } else {
            isWriting = false
            if (!item.silentLog) postLog("Falha ao enviar: ${item.cmd}")
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (currentState != ConnectionState.SCANNING) return
            val device = result.device ?: return
            stopScan()
            val name = device.name ?: DEVICE_NAME
            updateState(ConnectionState.CONNECTING, "Conectando a $name...")
            postLog("Encontrado: $name (${device.address})")
            bluetoothGatt = device.connectGatt(
                context,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        }

        override fun onScanFailed(errorCode: Int) {
            stopScan()
            updateState(ConnectionState.DISCONNECTED, "Erro no scan ($errorCode)")
            postLog("Falha no scan BLE: código $errorCode")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                postLog("GATT conectado. Descobrindo serviços...")
                gatt.discoverServices()
            } else {
                rxCharacteristic = null
                txCharacteristic = null
                writeQueue.clear()
                isWriting = false
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
                if (bluetoothGatt === gatt) {
                    bluetoothGatt = null
                }
                updateState(ConnectionState.DISCONNECTED, "Desconectado")
                postLog("Conexão encerrada (status=$status).")
            }
        }

        @SuppressLint("MissingPermission")
        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                postLog("Erro ao descobrir serviços (status=$status).")
                disconnect()
                return
            }

            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                postLog("Serviço NUS não encontrado no dispositivo.")
                disconnect()
                return
            }

            rxCharacteristic = service.getCharacteristic(CHAR_UUID_RX)
            txCharacteristic = service.getCharacteristic(CHAR_UUID_TX)

            if (rxCharacteristic == null) {
                postLog("Característica RX não encontrada.")
                disconnect()
                return
            }

            // Ativa notificacoes TX (ESP32 -> Celular)
            txCharacteristic?.let { tx ->
                gatt.setCharacteristicNotification(tx, true)
                val cccd = tx.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        gatt.writeDescriptor(cccd)
                    }
                }
            }

            updateState(ConnectionState.CONNECTED, "Conectado: $DEVICE_NAME")
            postLog("Pronto! Comandos BLE ativos.")
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            drainWriteQueue()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.removeCallbacks(writeWatchdogRunnable)
            isWriting = false
            drainWriteQueue()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncoming(value)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.let { handleIncoming(it) }
            }
        }
    }

    private fun handleIncoming(bytes: ByteArray) {
        val text = String(bytes, StandardCharsets.UTF_8).trim()
        if (text.isNotEmpty()) {
            mainHandler.post { listener.onMessageReceived(text) }
        }
    }

    private fun updateState(state: ConnectionState, message: String) {
        currentState = state
        mainHandler.post { listener.onStateChanged(state, message) }
    }

    private fun postLog(message: String) {
        mainHandler.post { listener.onLog(message) }
    }
}
