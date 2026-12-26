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

    suspend fun sendCommand(cmd: String, timeoutMs: Long = 2000): String = withContext(Dispatchers.IO) {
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
        val sb = StringBuilder("=== ТЕСТ TOYOTA KWP (АКПП) ===\n")

        // Тест 1: Toyota KWP Fast Init (ATSP5)
        sendCommand("ATSP5", 500)
        sendCommand("ATSH 81 10 F1", 400)
        val fastInit = sendCommand("81", 3000)
        sendCommand("ATSH 82 10 F1", 400)
        val r5_d9 = sendCommand("21D9", 2500)
        val r5_01 = sendCommand("2101", 2500)
        sb.append("FastInit(81): $fastInit\n21D9: $r5_d9\n2101: $r5_01\n\n")

        // Тест 2: Toyota KWP 5-Baud Init (ATSP4 + ATIIA 10, ждём 6 сек)
        sendCommand("ATSP4", 500)
        sendCommand("ATIIA 10", 400)
        sendCommand("ATSH 82 10 F1", 400)
        val r4_d9 = sendCommand("21D9", 6500)
        val r4_01 = sendCommand("2101", 2500)
        sb.append("SlowInit(ATSP4):\n21D9: $r4_d9\n2101: $r4_01\n")

        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 5000)
        return sb.toString()
    }

    suspend fun scanErrors(): String {
        val sb = StringBuilder()
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 500)
        sb.append("=== ДВС / АКПП (Mode 03) ===\n${sendCommand("03", 5000)}\n\n")

        sendCommand("ATSP4", 500)
        sendCommand("ATIIA 28", 500)
        sendCommand("ATSH 82 28 F1", 500)
        val dtc1 = sendCommand("13", 6500)
        val dtc2 = if (dtc1.contains("NO DATA") || dtc1.contains("ERROR") || dtc1.contains("7F")) sendCommand("18 00 FF 00", 3000) else ""
        sb.append("=== ABS / VSC / TRC (Адрес 28) ===\nОтвет 13: $dtc1")
        if (dtc2.isNotEmpty()) sb.append("\nОтвет 18: $dtc2")

        sendCommand("ATSP0", 500)
        sendCommand("ATIIA 13", 500)
        sendCommand("ATSH 68 6A F1", 500)
        sendCommand("0100", 5000)
        return sb.toString()
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 500)
        val c1 = sendCommand("04", 4000)
        sendCommand("ATSP4", 500)
        sendCommand("ATIIA 28", 500)
        sendCommand("ATSH 82 28 F1", 500)
        val c2 = sendCommand("14 FF 00", 6500)
        sendCommand("ATSP0", 500)
        sendCommand("ATIIA 13", 500)
        sendCommand("ATSH 68 6A F1", 500)
        sendCommand("0100", 5000)
        return "Сброс ДВС: $c1\nСброс ABS (28): $c2"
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
