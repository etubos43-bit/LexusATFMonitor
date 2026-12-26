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

        sendCommand("ATZ", 1200)
        sendCommand("ATE0")
        sendCommand("ATL0")
        sendCommand("ATS0")
        sendCommand("ATH1")
        sendCommand("ATSP3")
        sendCommand("ATIIA 13")
        sendCommand("ATWM 68 6A F1 01 00")
    }

    fun close() {
        try {
            inputStream?.close()
            outputStream?.close()
            socket?.close()
        } catch (_: Exception) {}
    }

    suspend fun sendCommand(cmd: String, waitMs: Long = 350): String = withContext(Dispatchers.IO) {
        val out = outputStream ?: return@withContext "NO STREAM"
        val inp = inputStream ?: return@withContext "NO STREAM"
        out.write((cmd + "\r").toByteArray())
        out.flush()
        val buf = StringBuilder()
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < waitMs + 1500) {
            if (inp.available() > 0) {
                val b = inp.read()
                if (b == -1) break
                val ch = b.toChar()
                if (ch == '>') break
                buf.append(ch)
            } else {
                delay(30)
                if (buf.isNotEmpty() && System.currentTimeMillis() - start > waitMs) break
            }
        }
        buf.toString().replace("\r", " ").replace("\n", " ").trim()
    }

    suspend fun scanErrors(): String {
        val sb = StringBuilder()
        sendCommand("ATSH 68 6A F1")
        sb.append("=== ДВС / АКПП (Mode 03) ===\n${sendCommand("03", 1500)}\n\n")
        sendCommand("ATSH 82 28 F1")
        sendCommand("ATIIA 28")
        val init = sendCommand("81", 1000)
        val dtc1 = sendCommand("13", 1500)
        val dtc2 = if (dtc1.contains("NO DATA") || dtc1.contains("ERROR") || dtc1.contains("7F")) sendCommand("18 00 FF 00", 1500) else ""
        sb.append("=== ABS / VSC / TRC (Адрес 28) ===\nInit: $init\nОтвет 13: $dtc1")
        if (dtc2.isNotEmpty()) sb.append("\nОтвет 18: $dtc2")
        sendCommand("ATIIA 13")
        return sb.toString()
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSH 68 6A F1")
        val c1 = sendCommand("04", 1500)
        sendCommand("ATSH 82 28 F1")
        sendCommand("ATIIA 28")
        sendCommand("81", 800)
        val c2 = sendCommand("14 FF 00", 1500)
        sendCommand("ATIIA 13")
        return "Сброс ДВС: $c1\nСброс ABS (28): $c2"
    }

    fun parseCoolant(raw: String): Int? {
        val clean = raw.replace(" ", "")
        val idx = clean.indexOf("4105")
        return if (idx != -1 && clean.length >= idx + 6) clean.substring(idx + 4, idx + 6).toIntOrNull(16)?.minus(40) else null
    }

    fun parseAtf(raw: String, pid: String): Int? {
        val clean = raw.replace(" ", "")
        val marker = if (pid == "21D9") "61D9" else "6101"
        val idx = clean.indexOf(marker)
        if (idx != -1 && clean.length >= idx + 6) {
            val t = clean.substring(idx + 4, idx + 6).toIntOrNull(16)?.minus(40) ?: return null
            if (t in -40..180) return t
        }
        return null
    }
}
