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
        val sb = StringBuilder("=== ПОИСК РАБОЧЕГО PID АКПП ===\n")
        // 1. Проверяем ISO 9141-2 с физическим адресом блока 10 (68 10 F1) и адресом АКПП 18 (68 18 F1)
        sendCommand("ATSP3", 500)
        val isoHeaders = listOf("ATSH 68 10 F1", "ATSH 68 18 F1", "ATSH 68 6A F1")
        val pids = listOf("21D9", "2101", "21B4")
        for (h in isoHeaders) {
            sendCommand(h, 400)
            for (p in pids) {
                val r = sendCommand(p, 1500)
                if (!r.contains("NO DATA") && !r.contains("ERROR") && !r.contains("7F")) {
                    sb.append("OK! $h + $p -> $r\n")
                }
            }
        }
        // 2. Проверяем KWP2000 (ATSP4) с заголовком 82 10 F1
        sendCommand("ATSP4", 500)
        sendCommand("ATIIA 10", 400)
        sendCommand("ATSH 82 10 F1", 400)
        sendCommand("81", 3000)
        for (p in pids) {
            val r = sendCommand(p, 1500)
            if (!r.contains("NO DATA") && !r.contains("ERROR") && !r.contains("7F")) {
                sb.append("OK! KWP 82 10 F1 + $p -> $r\n")
            }
        }
        // Возврат в стандартный режим
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 400)
        return sb.toString()
    }

    suspend fun scanErrors(): String {
        val sb = StringBuilder()
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 500)
        sb.append("=== ДВС / АКПП (Mode 03) ===\n${sendCommand("03", 4000)}\n\n")
        sendCommand("ATSP4", 500)
        sendCommand("ATSH 82 28 F1", 500)
        sendCommand("ATIIA 28", 500)
        val init = sendCommand("81", 4000)
        val dtc1 = sendCommand("13", 3000)
        val dtc2 = if (dtc1.contains("NO DATA") || dtc1.contains("ERROR") || dtc1.contains("7F")) sendCommand("18 00 FF 00", 3000) else ""
        sb.append("=== ABS / VSC / TRC (Адрес 28) ===\nInit: $init\nОтвет 13: $dtc1")
        if (dtc2.isNotEmpty()) sb.append("\nОтвет 18: $dtc2")
        sendCommand("ATSP0", 500)
        sendCommand("ATIIA 13", 500)
        sendCommand("ATSH 68 6A F1", 500)
        return sb.toString()
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSP0", 500)
        sendCommand("ATSH 68 6A F1", 500)
        val c1 = sendCommand("04", 3000)
        sendCommand("ATSP4", 500)
        sendCommand("ATSH 82 28 F1", 500)
        sendCommand("ATIIA 28", 500)
        sendCommand("81", 3000)
        val c2 = sendCommand("14 FF 00", 3000)
        sendCommand("ATSP0", 500)
        sendCommand("ATIIA 13", 500)
        sendCommand("ATSH 68 6A F1", 500)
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
