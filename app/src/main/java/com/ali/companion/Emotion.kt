package com.ali.companion

/**
 * The 16 expressions of the character pack.
 * [key] is also the file name: assets/character/busts/<key>.webp
 * [fx] is an emoji that floats up from the mascot when the emotion is shown.
 */
enum class Emotion(val key: String, val ar: String, val fx: String?) {
    NEUTRAL("neutral", "هادئة", null),
    HAPPY("happy", "سعيدة", "✨"),
    GENTLE_SMILE("gentle_smile", "ابتسامة", "🌸"),
    LAUGHING("laughing", "تضحك", "✨"),
    SHY("shy", "خجولة", "💕"),
    EMBARRASSED("embarrassed", "محرجة", "💦"),
    ANGRY("angry", "غاضبة", "💢"),
    ANNOYED("annoyed", "منزعجة", "💢"),
    SAD("sad", "حزينة", "💧"),
    CRYING("crying", "تبكي", "💧"),
    SURPRISED("surprised", "متفاجئة", "❗"),
    CURIOUS("curious", "فضولية", "❓"),
    CONFUSED("confused", "محتارة", "❓"),
    SLEEPY("sleepy", "نعسانة", "💤"),
    THINKING("thinking", "تفكر", "💭"),
    TEASING("teasing", "تمزح", "😜");

    companion object {
        fun from(s: String?): Emotion {
            val k = s?.trim()?.lowercase()?.replace(' ', '_') ?: return NEUTRAL
            return values().firstOrNull { it.key == k } ?: NEUTRAL
        }

        val keysCsv: String get() = values().joinToString(", ") { it.key }
    }
}
