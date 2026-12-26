package com.lexus.atfmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var spinnerDevices: Spinner
    private lateinit var btnConnect: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvAtfTemp: TextView
    private lateinit var spinnerHeader: Spinner
    private lateinit var spinnerPid: Spinner
    private lateinit var cbAtfAlarm: CheckBox
    private lateinit var spinnerAtfThreshold: Spinner
    private lateinit var tvCoolantTemp: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvTimer: TextView
    private lateinit var btnTimer10: Button
    private lateinit var btnTimer15: Button
    private lateinit var btnTimerStop: Button
    private lateinit var btnScanErrors: Button
    private lateinit var btnClearErrors: Button
    private lateinit var tvRawLog: TextView

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var pairedDevices: List<BluetoothDevice> = emptyList()
    private var socket: BluetoothSocket? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null

    private var isMonitoring = false
    private var monitorJob: Job? = null
    private var countDownTimer: CountDownTimer? = null
    private var alarmTriggered = false
    private var pendingDiagnosticCommand: String? = null

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val headerOptions = listOf("ATSH 68 6A F1", "ATSH 82 10 F1")
    private val pidOptions = listOf("21D9", "2101")
    private val thresholdOptions = listOf(20, 25, 30, 35, 40, 50)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        spinnerDevices = findViewById(R.id.spinnerDevices)
        btnConnect = findViewById(R.id.btnConnect)
        tvStatus = findViewById(R.id.tvStatus)
        tvAtfTemp = findViewById(R.id.tvAtfTemp)
        spinnerHeader = findViewById(R.id.spinnerHeader)
        spinnerPid = findViewById(R.id.spinnerPid)
        cbAtfAlarm = findViewById(R.id.cbAtfAlarm)
        spinnerAtfThreshold = findViewById(R.id.spinnerAtfThreshold)
        tvCoolantTemp = findViewById(R.id.tvCoolantTemp)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvTimer = findViewById(R.id.tvTimer)
        btnTimer10 = findViewById(R.id.btnTimer10)
        btnTimer15 = findViewById(R.id.btnTimer15)
        btnTimerStop = findViewById(R.id.btnTimerStop)
        btnScanErrors = findViewById(R.id.btnScanErrors)
        btnClearErrors = findViewById(R.id.btnClearErrors)
        tvRawLog = findViewById(R.id.tvRawLog)

        bluetoothAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

        spinnerHeader.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, headerOptions)
        spinnerPid.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, pidOptions)
        spinnerAtfThreshold.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, thresholdOptions.map { "+$it °C" })
        spinnerAtfThreshold.setSelection(1)

        btnConnect.setOnClickListener { if (isMonitoring) stopMonitoring() else startMonitoring() }
        btnTimer10.setOnClickListener { startWarmupTimer(10) }
        btnTimer15.setOnClickListener { startWarmupTimer(15) }
        btnTimerStop.setOnClickListener {
            countDownTimer?.cancel()
            tvTimer.text = "Таймер: Стоп"
        }
        btnScanErrors.setOnClickListener {
            if (!isMonitoring) Toast.makeText(this, "Сначала подключитесь к ELM327", Toast.LENGTH_SHORT).show()
            else {
                pendingDiagnosticCommand = "SCAN"
                tvRawLog.text = "Запрос чтения ошибок ДВС и ABS (28)..."
            }
        }
        btnClearErrors.setOnClickListener {
            if (!isMonitoring) Toast.makeText(this, "Сначала подключитесь к ELM327", Toast.LENGTH_SHORT).show()
            else {
                AlertDialog.Builder(this)
                    .setTitle("Сброс ошибок")
                    .setMessage("Очистить коды неисправностей ДВС и ABS/VSC?")
                    .setPositiveButton("Да") { _, _ ->
                        pendingDiagnosticCommand = "CLEAR"
                        tvRawLog.text = "Отправка команды сброса ошибок..."
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
        checkBluetoothPermissions()
    }

    private fun checkBluetoothPermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        val missing = perms.filter { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        else loadPairedDevices()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        loadPairedDevices()
    }

    @SuppressLint("MissingPermission")
    private fun loadPairedDevices() {
        val devices = bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
        pairedDevices = devices
        val names = if (devices.isEmpty()) listOf("Нет сопряжённых BT устройств")
        else devices.map { "${it.name ?: "Unknown"} (${it.address})" }
        spinnerDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val idx = devices.indexOfFirst { (it.name ?: "").contains("OBD", true) || (it.name ?: "").contains("ELM", true) || (it.name ?: "").contains("FW202", true) }
        if (idx >= 0) spinnerDevices.setSelection(idx)
    }

    @SuppressLint("MissingPermission")
    private fun startMonitoring() {
        if (pairedDevices.isEmpty()) {
            loadPairedDevices()
            if (pairedDevices.isEmpty()) {
                Toast.makeText(this, "Сопрягите Foxwell FW202 в настройках Bluetooth", Toast.LENGTH_LONG).show()
                return
            }
        }
        val device = pairedDevices[spinnerDevices.selectedItemPosition]
        isMonitoring = true
        alarmTriggered = false
        btnConnect.text = "Стоп"

        monitorJob = CoroutineScope(Dispatchers.IO).launch {
            while (isMonitoring) {
                try {
                    updateStatus("Подключение к ${device.name}...")
                    closeSocket()
                    val tmpSocket = device.createRfcommSocketToServiceRecord(sppUuid)
                    bluetoothAdapter?.cancelDiscovery()
                    tmpSocket.connect()
                    socket = tmpSocket
                    inputStream = tmpSocket.inputStream
                    outputStream = tmpSocket.outputStream

                    updateStatus("Инициализация K-Line (Lexus RX300)...")
                    initElm327()
                    updateStatus("Подключено: ${device.name}")

                    var lastHeader = ""
                    while (isMonitoring && socket?.isConnected == true) {
                        val diagCmd = pendingDiagnosticCommand
                        if (diagCmd != null) {
                            pendingDiagnosticCommand = null
                            if (diagCmd == "SCAN") runDiagnosticsScan() else if (diagCmd == "CLEAR") runDiagnosticsClear()
                            lastHeader = ""
                        }

                        val selectedHeader = headerOptions[spinnerHeader.selectedItemPosition]
                        val selectedPid = pidOptions[spinnerPid.selectedItemPosition]
                        if (selectedHeader != lastHeader) {
                            sendCommand(selectedHeader)
                            lastHeader = selectedHeader
                        }

                        val rawAtf = sendCommand(selectedPid)
                        val atfC = parseAtfTemp(rawAtf, selectedPid)

                        sendCommand("ATSH 68 6A F1")
                        lastHeader = "ATSH 68 6A F1"
                        val rawCoolant = sendCommand("0105")
                        val coolantC = parseCoolantTemp(rawCoolant)

                        val voltStr = sendCommand("ATRV").replace(">", "").trim()

                        withContext(Dispatchers.Main) {
                            tvAtfTemp.text = if (atfC != null) "$atfC °C" else "-- °C"
                            tvCoolantTemp.text = if (coolantC != null) "$coolantC °C" else "-- °C"
                            tvVoltage.text = if (voltStr.isNotEmpty()) voltStr else "--.- V"
                            tvRawLog.text = "HDR: $selectedHeader | PID: $selectedPid\nATF RAW: $rawAtf\nECT RAW: $rawCoolant | BAT: $voltStr"
                            checkAtfAlarm(atfC)
