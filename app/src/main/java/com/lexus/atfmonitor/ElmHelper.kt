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

    suspend fun probeAtfPids(): String {
        val sb = StringBuilder("=== TOYOTA K-LINE ТЕСТ ===\n")

        // 1. Toyota KWP2000 с адресом 13 (заводской для RX300 1MZ-FE)
        sendCommand("ATPC", 400)
        sendCommand("ATSP4", 400)
        sendCommand("ATIIA 13", 400)
        sendCommand("ATST 64", 400)
        sendCommand("ATSH 82 10 F1", 400)
        val r13_01 = sendCommand("2101", 7000)
        val r13_d9 = sendCommand("21D9", 2500)
        sb.append("IIA13 (82 10 F1):\n2101: $r13_01\n21D9: $r13_d9\n\n")

        // 2. ISO 9141-2 с адресом 13 (заводской для старых Toyota/Lexus)
        sendCommand("ATPC", 400)
        sendCommand("ATSP3", 400)
        sendCommand("ATIIA 13", 400)
        sendCommand("ATST 64", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val iso13_01 = sendCommand("2101", 7000)
        val iso13_d9 = sendCommand("21D9", 2500)
        sb.append("ISO IIA13 (68 6A F1):\n2101: $iso13_01\n21D9: $iso13_d9\n")

        // Возврат в стабильный режим для ОЖ и бортсети
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 6000)
        return sb.toString()
    }

    suspend fun scanErrors(): String {
        val sb = StringBuilder()
        sendCommand("ATSP0", 400)
        sendCommand("ATSH 68 6A F1", 400)
        sb.append("=== ДВС (Mode 03) ===\n${sendCommand("03", 5000)}\n\n")

        // ABS / VSC / TRC (адрес 28) по Toyota KWP (ATSP4 + ATIIA 28 + ATST 64)
        sendCommand("ATPC", 400)
        sendCommand("ATSP4", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATST 64", 400)
        sendCommand("ATSH 82 28 F1", 400)
        val abs1 = sendCommand("13", 7000)
        val abs2 = if (abs1.contains("NO DATA") || abs1.contains("ERROR") || abs1.contains("7F")) sendCommand("2101", 2500) else ""
        sb.append("=== ABS (IIA 28) ===\n13: $abs1")
        if (abs2.isNotEmpty()) sb.append("\n2101: $abs2")

        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 6000)
        return sb.toString()
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSP0", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val c1 = sendCommand("04", 3500)
        sendCommand("ATPC", 400)
        sendCommand("ATSP4", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATSH 82 28 F1", 400)
        val c2 = sendCommand("14", 7000)
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSP0", 500)
        sendCommand("0100", 6000)
        return "Сброс ДВС: $c1\nСброс ABS: $c2"
    }

    fun parseCoolant(raw: String): Int? {
        val clean = raw.replace(" ", "")
        val idx = clean.indexOf("4105")
        return if (idx != -1 && clean.length >= idx + 6) clean.substring(idx + 4, idx + 6).toIntOrNull(16)?.minus(40) else null
    }

    fun parseAtf(raw: String, pid: String): Int? {
        val clean = raw.replace(" ", "")
        val marker = when (pid) {
            "21D9" -> "61D9"
            "21B4" -> "61B4"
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
