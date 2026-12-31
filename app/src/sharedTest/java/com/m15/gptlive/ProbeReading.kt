package com.m15.gptlive

internal data class ProbePort(val requested: Boolean, val expectedId: Int?, val actualId: Int, val actualType: Int) {
    fun problem(label: String): String? = when {
        !requested -> null
        expectedId == null -> "$label: Android ещё не подтвердил ID выбранного порта"
        expectedId != actualId -> "$label: запрошен #$expectedId, Android использовал #$actualId"
        else -> null
    }
}

internal data class ProbeReading(
    val input: ProbePort, val output: ProbePort,
    val inputMin: Int, val inputMax: Int, val systemSilenced: Boolean,
    val outputMuted: Boolean, val volume: Int, val playedFrames: Int, val sampleRate: Int, val markerDetected: Boolean,
) {
    val problems: List<String> get() = listOfNotNull(
        input.problem("Микрофон"), output.problem("Вывод"),
        when {
            systemSilenced -> "Android заглушил микрофон"
            inputMin >= inputMax -> "Сигнал микрофона не подтверждён: PCM постоянный"
            else -> null
        },
        "Вывод заглушён или установлена нулевая громкость".takeIf { outputMuted || volume == 0 },
        "Тестовый тон не воспроизведён полностью".takeIf { playedFrames < sampleRate / 4 },
    )

    override fun toString() = "mic #${input.actualId} type=${input.actualType} PCM=$inputMin..$inputMax; " +
        "out #${output.actualId} type=${output.actualType} volume=$volume; $playedFrames frames at $sampleRate Hz; " +
        (if (markerDetected) "тестовый звук обнаружен на входе | " else "тестовый звук на входе не обнаружен | ") +
        problems.joinToString(" | ").ifEmpty { "цифровой сигнал и маршруты подтверждены" }
}
