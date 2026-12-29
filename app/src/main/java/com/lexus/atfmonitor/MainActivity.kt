package com.lexus.atfmonitor

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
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

class MainActivity : AppCompatActivity() {

    private lateinit var spinnerDevices: Spinner
    private lateinit var btnConnect: Button
    private lateinit var btnAbsLive: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvAtfTemp: TextView
    private lateinit var spinnerHeader: Spinner
    private lateinit var spinnerPid: Spinner
    private lateinit var cbAtfAlarm: CheckBox
    private lateinit var spinnerAtfThreshold: Spinner
    private lateinit var tvCoolantTemp: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvRawLog: TextView

    private var bluetoothAdapter: BluetoothAdapter? = null
    private lateinit var elm: ElmHelper
    private var pairedDevices: List<BluetoothDevice> = emptyList()
    private var isMonitoring = false
    private var isAbsMode = false
    private var absInitialized = false
    private var monitorJob: Job? = null
    private var countDownTimer: CountDownTimer? = null
    private var alarmTriggered = false
    private var pendingCmd: String? = null

    private val headers = listOf("ATSH 68 6A F1", "ATSH 68 10 F1", "ATSH 82 10 F1")
    private val pids = listOf("01B4", "01AC", "01D6", "21D9", "2101")
    private val thresholds = listOf(20, 25, 30, 35, 40, 50)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        spinnerDevices = findViewById(R.id.spinnerDevices)
        btnConnect = findViewById(R.id.btnConnect)
        btnAbsLive = findViewById(R.id.btnAbsLive)
        tvStatus = findViewById(R.id.tvStatus)
        tvAtfTemp = findViewById(R.id.tvAtfTemp)
        spinnerHeader = findViewById(R.id.spinnerHeader)
        spinnerPid = findViewById(R.id.spinnerPid)
        cbAtfAlarm = findViewById(R.id.cbAtfAlarm)
        spinnerAtfThreshold = findViewById(R.id.spinnerAtfThreshold)
        tvCoolantTemp = findViewById(R.id.tvCoolantTemp)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvTimer = findViewById(R.id.tvTimer)
        tvRawLog = findViewById(R.id.tvRawLog)

        bluetoothAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        elm = ElmHelper(bluetoothAdapter)
        spinnerHeader.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, headers)
        spinnerPid.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, pids)
        spinnerAtfThreshold.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, thresholds.map { "+$it °C" })
        spinnerAtfThreshold.setSelection(1)

        btnConnect.setOnClickListener { if (isMonitoring) stopMonitoring() else startMonitoring() }
        btnAbsLive.setOnClickListener {
            if (!isMonitoring) { Toast.makeText(this, "Сначала подключитесь к ELM327", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            isAbsMode = !isAbsMode; absInitialized = false
            btnAbsLive.text = if (isAbsMode) "Вернуть АКПП" else "Тест ABS"
            if (!isAbsMode) pendingCmd = "RETURN_ENGINE"
        }
        findViewById<Button>(R.id.btnTimer10).setOnClickListener { startTimer(10) }
        findViewById<Button>(R.id.btnTimer15).setOnClickListener { startTimer(15) }
        findViewById<Button>(R.id.btnTimerStop).setOnClickListener { countDownTimer?.cancel(); tvTimer.text = "Таймер: Стоп" }
        findViewById<Button>(R.id.btnScanErrors).setOnClickListener { if (isMonitoring && !isAbsMode) pendingCmd = "SCAN" }
        findViewById<Button>(R.id.btnClearErrors).setOnClickListener {
            if (isMonitoring && !isAbsMode) AlertDialog.Builder(this).setTitle("Сброс ошибок").setMessage("Очистить ошибки ДВС/АКПП?")
                .setPositiveButton("Да") { _, _ -> pendingCmd = "CLEAR" }.setNegativeButton("Отмена", null).show()
        }
        checkPerms()
    }

    private fun checkPerms() {
        val p = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { p.add(Manifest.permission.BLUETOOTH_CONNECT); p.add(Manifest.permission.BLUETOOTH_SCAN) }
        val m = p.filter { ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (m.isNotEmpty()) ActivityCompat.requestPermissions(this, m.toTypedArray(), 101) else loadDevices()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, gr: IntArray) { super.onRequestPermissionsResult(rc, p, gr); loadDevices() }

    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        pairedDevices = bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
        val names = if (pairedDevices.isEmpty()) listOf("Нет BT устройств") else pairedDevices.map { "${it.name ?: "BT"} (${it.address})" }
        spinnerDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val idx = pairedDevices.indexOfFirst { (it.name ?: "").contains("OBD", true) || (it.name ?: "").contains("ELM", true) || (it.name ?: "").contains("FW202", true) }
        if (idx >= 0) spinnerDevices.setSelection(idx)
    }

    @SuppressLint("MissingPermission")
    private fun startMonitoring() {
        if (pairedDevices.isEmpty()) { loadDevices(); if (pairedDevices.isEmpty()) return }
        val dev = pairedDevices[spinnerDevices.selectedItemPosition]
        isMonitoring = true; isAbsMode = false; absInitialized = false; alarmTriggered = false
        btnConnect.text = "Стоп"; btnAbsLive.text = "Тест ABS"

        monitorJob = CoroutineScope(Dispatchers.IO).launch {
            while (isMonitoring) {
                try {
                    setStatus("Подключение к ${dev.name}...")
                    elm.connectAndInit(dev)
                    setStatus("Подключено: ${dev.name}")
                    var lastHdr = ""
                    while (isMonitoring && elm.isConnected) {
                        val cmd = pendingCmd
                        if (cmd != null) {
                            pendingCmd = null
                            if (cmd == "RETURN_ENGINE") { withContext(Dispatchers.Main) { tvRawLog.text = "Возврат к АКПП..." }; elm.returnToEngineMode() }
                            else { val res = if (cmd == "SCAN") elm.scanErrors() else elm.clearErrors(); withContext(Dispatchers.Main) { tvRawLog.text = res }; delay(4000) }
                            lastHdr = ""
                        }
                        if (isAbsMode) {
                            if (!absInitialized) { val m = elm.initAbsMode(); absInitialized = true; withContext(Dispatchers.Main) { tvRawLog.text = m } ; delay(4000)}
                            val absData = elm.readAbsSensors()
                            withContext(Dispatchers.Main) { tvRawLog.text = absData }
                            delay(500)
                        } else {
                            val hdr = headers[spinnerHeader.selectedItemPosition]; val pid = pids[spinnerPid.selectedItemPosition]
                            if (hdr != lastHdr) { elm.sendCommand(hdr, 400); lastHdr = hdr }
                            val rawAtf = elm.sendCommand(pid, 1500); val atf = elm.parseAtf(rawAtf, pid)
                            elm.sendCommand("ATSH 68 6A F1", 400); lastHdr = "ATSH 68 6A F1"
                            val rawEct = elm.sendCommand("0105", 1500); val ect = elm.parseCoolant(rawEct)
                            val volt = elm.sendCommand("ATRV", 600).replace(">", "").trim()
                            withContext(Dispatchers.Main) {
                                tvAtfTemp.text = if (atf != null) "$atf °C" else "-- °C"
                                tvCoolantTemp.text = if (ect != null) "$ect °C" else "-- °C"
                                tvVoltage.text = volt.ifEmpty { "--.- V" }
                                if (pendingCmd == null) tvRawLog.text = "HDR: $hdr | PID: $pid\nATF: $rawAtf\nECT: $rawEct | BAT: $volt"
                                checkAlarm(atf)
                            }
                            delay(1200)
                        }
                    }
                } catch (e: Exception) { setStatus("Обрыв: ${e.message}"); elm.close(); absInitialized = false; delay(3000) }
            }
        }
    }

    private fun stopMonitoring() { isMonitoring = false; isAbsMode = false; monitorJob?.cancel(); elm.close(); btnConnect.text = "Подкл."; btnAbsLive.text = "Тест ABS"; tvStatus.text = "Статус: Отключено" }

    private fun checkAlarm(atf: Int?) {
        if (atf == null || !cbAtfAlarm.isChecked) return
        val th = thresholds[spinnerAtfThreshold.selectedItemPosition]
        if (atf >= th && !alarmTriggered) {
            alarmTriggered = true
            try { ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200) } catch (_: Exception) {}
            Toast.makeText(this, "АКПП прогрета до +$atf °C!", Toast.LENGTH_LONG).show()
        } else if (atf < th - 3) alarmTriggered = false
    }

    private fun startTimer(min: Int) {
        countDownTimer?.cancel()
        countDownTimer = object : CountDownTimer(min * 60000L, 1000) {
            override fun onTick(ms: Long) { val s = ms / 1000; tvTimer.text = String.format("Таймер %02d:%02d", s / 60, s % 60) }
            override fun onFinish() { tvTimer.text = "Таймер 00:00"; try { ToneGenerator(AudioManager.STREAM_ALARM, 100).startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200) } catch (_: Exception) {} }
        }.start()
    }
    private suspend fun setStatus(t: String) = withContext(Dispatchers.Main) { tvStatus.text = "Статус: $t" }
    override fun onDestroy() { super.onDestroy(); countDownTimer?.cancel(); stopMonitoring() }
}
