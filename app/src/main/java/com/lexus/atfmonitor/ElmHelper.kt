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
        sendCommand("ATSP3", 500)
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
        val sb = StringBuilder("=== TOYOTA ISO 9141-2 (ATSP3) ===\n")

        // 1. Проверка расширенных PID в текущем OBD-режиме (адрес 33)
        sendCommand("ATSP3", 400)
        sendCommand("ATSH 68 6A F1", 400)
        for (p in listOf("01B4", "01D9", "01A1")) {
            val r = sendCommand(p, 1500)
            if (!r.contains("NO DATA") && !r.contains("ERROR")) sb.append("OBD $p: $r\n")
        }

        // 2. Заводской вход Toyota через ATIIA 13 (ISO 9141-2)
        sendCommand("ATPC", 400)
        sendCommand("ATSP3", 400)
        sendCommand("ATIIA 13", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val r13_d9 = sendCommand("21D9", 6500)
        val r13_01 = sendCommand("2101", 2000)
        sb.append("IIA 13 -> 21D9: $r13_d9 | 2101: $r13_01\n")

        // 3. Заводской вход Toyota через ATIIA 10 (ISO 9141-2)
        sendCommand("ATPC", 400)
        sendCommand("ATSP3", 400)
        sendCommand("ATIIA 10", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val r10_d9 = sendCommand("21D9", 6500)
        val r10_01 = sendCommand("2101", 2000)
        sb.append("IIA 10 -> 21D9: $r10_d9 | 2101: $r10_01\n")

        // Возврат на стандартный адрес 33 для ОЖ
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 6000)
        return sb.toString()
    }

    suspend fun scanErrors(): String {
        val sb = StringBuilder()
        sendCommand("ATSP3", 400)
        sendCommand("ATSH 68 6A F1", 400)
        sb.append("=== ДВС (Mode 03) ===\n${sendCommand("03", 4000)}\n\n")

        // ABS / VSC / TRC (адрес 28) по ISO 9141-2 (ATSP3 + ATIIA 28)
        sendCommand("ATPC", 400)
        sendCommand("ATSP3", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val absDtc = sendCommand("13", 6500)
        val absDtc2 = if (absDtc.contains("NO DATA") || absDtc.contains("ERROR")) sendCommand("2101", 2000) else ""
        sb.append("=== ABS (ATIIA 28 на ATSP3) ===\n13: $absDtc")
        if (absDtc2.isNotEmpty()) sb.append("\n2101: $absDtc2")

        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
        sendCommand("ATSH 68 6A F1", 400)
        sendCommand("0100", 6000)
        return sb.toString()
    }

    suspend fun clearErrors(): String {
        sendCommand("ATSP3", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val c1 = sendCommand("04", 3500)
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 28", 400)
        val c2 = sendCommand("14", 6500)
        sendCommand("ATPC", 400)
        sendCommand("ATIIA 33", 400)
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
