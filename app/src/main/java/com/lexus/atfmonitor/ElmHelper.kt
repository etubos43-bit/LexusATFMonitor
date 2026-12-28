package com.lexus.atfmonitor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class ElmHelper(private val adapter: BluetoothAdapter?) {

    private var socket: BluetoothSocket? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    suspend fun connectAndInit(device: BluetoothDevice) = withContext(Dispatchers.IO) {
        close()
        val tmp = device.createRfcommSocketToServiceRecord(sppUuid)
        adapter?.cancelDiscovery()
        tmp.connect()
        socket = tmp
        inputStream = tmp.inputStream
        outputStream = tmp.outputStream

        sendCommand("ATZ", 1500)
        sendCommand("ATE0", 400)
        sendCommand("ATL0", 400)
        sendCommand("ATS0", 400)
        sendCommand("ATH1", 400)
        sendCommand("ATSP0", 500)
        sendCommand("0100", 6000)
    }

    fun close() {
        try {
            inputStream?.close()
            outputStream?.close()
            socket?.close()
        } catch (_: Exception) {}
    }

    suspend fun sendCommand(cmd: String, timeoutMs: Long = 1800): String = withContext(Dispatchers.IO) {
        val out = outputStream ?: return@withContext "NO STREAM"
        val inp = inputStream ?: return@withContext "NO STREAM"
        while (inp.available() > 0) inp.read()
        out.write((cmd + "\r").toByteArray())
        out.flush()

        val buf = StringBuilder()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (inp.available() > 0) {
                val b = inp.read()
                if (b == -1) break
                val ch = b.toChar()
                if (ch == '>') break
                buf.append(ch)
            } else {
                delay(35)
            }
        }
        buf.toString()
            .replace(cmd, "")
            .replace("\r", " ")
            .replace("\n", " ")
            .trim()
    }

    suspend fun initAbsMode(): String {
        sendCommand("ATPC", 400)
        sendCommand("ATSP5", 400)
        sendCommand("ATSH 81 28 F1", 400)
        val fast = sendCommand("81", 2500)
        if (!fast.contains("ERROR") && !fast.contains("NO DATA") && fast.contains("C1")) {
            sendCommand("ATSH 82 28 F1", 400)
            return "ABS подключен (Fast Init)"
        }
        sendCommand("ATPC", 400)
        sendCommand("ATSP4", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATST 64", 400)
        sendCommand("ATSH 82 28 F1", 400)
        val slow = sendCommand("81", 6500)
        return "ABS Init: $slow"
    }

    suspend fun readAbsSensors(): String {
        val rWheels = sendCommand("2101", 1200)
        val rSteerYaw = sendCommand("2102", 1200)
        val wheelsText = parseWheels(rWheels)
        val steerText = parseSteerAndYaw(rSteerYaw)
        return "$wheelsText\n$steerText\nRAW01: $rWheels\nRAW02: $rSteerYaw"
    }

    suspend fun returnToEngineMode() {
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 6000)
    }

    private fun parseWheels(raw: String): String {
        val clean = raw.replace(" ", "")
        val idx = clean.indexOf("6101")
        if (idx != -1 && clean.length >= idx + 12) {
            val fl = clean.substring(idx + 4, idx + 6).toIntOrNull(16) ?: 0
            val fr = clean.substring(idx + 6, idx + 8).toIntOrNull(16) ?: 0
            val rl = clean.substring(idx + 8, idx + 10).toIntOrNull(16) ?: 0
            val rr = clean.substring(idx + 10, idx + 12).toIntOrNull(16) ?: 0
            return "Колёса (км/ч): FL=$fl | FR=$fr | RL=$rl | RR=$rr"
        }
        return "Колёса: ожидание данных..."
    }

    private fun parseSteerAndYaw(raw: String): String {
        val clean = raw.replace(" ", "")
        val idx = clean.indexOf("6102")
        if (idx != -1 && clean.length >= idx + 12) {
            val b1 = clean.substring(idx + 4, idx + 6).toIntOrNull(16) ?: 0
            val b2 = clean.substring(idx + 6, idx + 8).toIntOrNull(16) ?: 0
            val yawRaw = clean.substring(idx + 8, idx + 10).toIntOrNull(16) ?: 128
            val decRaw = clean.substring(idx + 10, idx + 12).toIntOrNull(16) ?: 128
            val rawAngle = (b1 shl 8) or b2
            val signedAngle = if (rawAngle > 32767) rawAngle - 65536 else rawAngle
            val deg = String.format("%.1f", signedAngle * 0.1)
            val yaw = yawRaw - 128
            val decel = decRaw - 128
            return "Руль: $deg° | Рысканье: $yaw | Замедл: $decel"
        }
        return "Руль / Рысканье: ожидание данных..."
    }

    suspend fun scanErrors(): String {
        sendCommand("ATSH 68 6A F1", 400)
        val dtc = sendCommand("03", 2000)
        val clean = dtc.replace(" ", "")
        val status = if (clean.contains("43000000000000")) "Ошибок ДВС/АКПП нет (Чисто)" else "Коды: $dtc"
        return "=== ДИАГНОСТИКА ДВС/АКПП ===\n$status"
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSH 68 6A F1", 400)
        val c1 = sendCommand("04", 2500)
        return "Сброс ошибок (04): $c1"
    }

    fun parseCoolant(raw: String): Int? {
        val clean = raw.replace(" ", "")
        val idx = clean.indexOf("4105")
        return if (idx != -1 && clean.length >= idx + 6) clean.substring(idx + 4, idx + 6).toIntOrNull(16)?.minus(40) else null
    }

    fun parseAtf(raw: String, pid: String): Int? {
        val clean = raw.replace(" ", "")
        if (pid == "01AC") {
            val idx = clean.indexOf("41AC")
            if (idx != -1 && clean.length >= idx + 8) {
                return clean.substring(idx + 6, idx + 8).toIntOrNull(16)?.minus(40)
            }
        }
        val marker = when {
            pid.startsWith("01") -> "41" + pid.substring(2)
            pid == "21D9" -> "61D9"
            else -> "6101"
        }
        val idx = clean.indexOf(marker)
        if (idx != -1 && clean.length >= idx + 6) {
            val t = clean.substring(idx + 4, idx + 6).toIntOrNull(16)?.minus(40) ?: return null
            if (t in -40..180) return t
        }
        return null
    }
}
