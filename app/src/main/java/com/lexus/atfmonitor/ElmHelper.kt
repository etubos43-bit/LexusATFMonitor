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
        val sb = StringBuilder("=== ПОДДЕРЖИВАЕМЫЕ PID (RX300) ===\n")
        sendCommand("ATSH 68 6A F1", 400)
        for (pid in listOf("0100", "0120", "0140", "0160", "0180", "01A0", "01C0")) {
            val r = sendCommand(pid, 1500)
            if (!r.contains("NO DATA") && !r.contains("ERROR")) {
                sb.append("$pid: $r\n")
            }
        }
        return sb.toString()
    }

    suspend fun scanErrors(): String {
        sendCommand("ATSH 68 6A F1", 400)
        val dtc = sendCommand("03", 2500)
        val pending = sendCommand("07", 2500)
        return "=== ОШИБКИ ДВС/АКПП ===\nСохраненные (03): $dtc\nОжидающие (07): $pending"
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

