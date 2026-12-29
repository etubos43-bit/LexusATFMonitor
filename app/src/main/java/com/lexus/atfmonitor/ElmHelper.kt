    suspend fun initAbsMode(): String {
        val sb = StringBuilder()
        // 1. KWP Fast Init (ATSP5)
        sendCommand("ATPC", 400)
        sendCommand("ATSP5", 400)
        sendCommand("ATSH 81 28 F1", 400)
        val r5 = sendCommand("81", 4000)
        if (r5.contains("C1")) {
            sendCommand("ATSH 82 28 F1", 400)
            return "ABS подключен (KWP Fast): $r5"
        }
        sb.append("Fast: $r5\n")

        // 2. KWP 5-Baud Init (ATSP4 + ATIIA 28, ждём 8 сек)
        sendCommand("ATPC", 400)
        sendCommand("ATSP4", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATST 64", 400)
        sendCommand("ATSH 82 28 F1", 400)
        val r4 = sendCommand("2101", 8000)
        if (r4.contains("61")) {
            return "ABS подключен (KWP Slow): $r4"
        }
        sb.append("Slow: $r4\n")

        // 3. ISO 9141-2 5-Baud Init (ATSP3 + ATIIA 28, ждём 8 сек)
        sendCommand("ATPC", 400)
        sendCommand("ATSP3", 400)
        sendCommand("ATIIA 28", 400)
        sendCommand("ATSH 68 6A F1", 400)
        val r3 = sendCommand("2101", 8000)
        sb.append("ISO28: $r3")
        return sb.toString()
    }
