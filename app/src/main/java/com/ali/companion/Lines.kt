package com.ali.companion

import java.util.Random

/** Local (free, offline) lines so the mascot feels alive even without AI. */
object Lines {
    private val rnd = Random()
    private fun <T> pick(l: List<T>): T = l[rnd.nextInt(l.size)]

    private val tapLines = listOf(
        Emotion.HAPPY to "هلا بيك! 😊",
        Emotion.SURPRISED to "أوه! خوّفتني!",
        Emotion.SHY to "ها... لا تلمسني هيج، أستحي.",
        Emotion.TEASING to "شتريد مني؟ 😏",
        Emotion.CURIOUS to "ها؟ شكو؟",
        Emotion.GENTLE_SMILE to "أنا هنا، تفضل.",
        Emotion.LAUGHING to "هههه يدغدغ!",
        Emotion.ANNOYED to "كافي، خلّني أرتاح شوي.",
        Emotion.EMBARRASSED to "ليش تباوعلي هيج...؟"
    )

    fun tap(): Pair<Emotion, String> = pick(tapLines)

    fun tapHead(level: Int): Pair<Emotion, String> = pick(
        when (level) {
            0 -> listOf(
                Emotion.SHY to "ها... لا تلمس راسي، لسه ما نعرف بعض زين.",
                Emotion.EMBARRASSED to "أ-أوه... هذا راسي!",
                Emotion.SURPRISED to "ليش راسي؟!"
            )
            1 -> listOf(
                Emotion.SHY to "هههه لا تمسح راسي هيج..",
                Emotion.HAPPY to "حلو... بس لا تخرّب شعري.",
                Emotion.GENTLE_SMILE to "ممم، لطيف منك."
            )
            else -> listOf(
                Emotion.HAPPY to "حلو... مرتاحة هيج ✨",
                Emotion.GENTLE_SMILE to "راسي بإيدك دائماً مرتاح.",
                Emotion.SHY to "لا تخليني أستحي قدام الناس!"
            )
        }
    )

    fun tapBody(level: Int): Pair<Emotion, String> = pick(
        when (level) {
            0 -> listOf(
                Emotion.ANNOYED to "ليش تلمسني؟ خلّ شوية مسافة.",
                Emotion.SURPRISED to "أوه! خوّفتني!",
                Emotion.CURIOUS to "ها؟ شكو؟"
            )
            1 -> listOf(
                Emotion.TEASING to "شتريد مني؟ 😏",
                Emotion.LAUGHING to "هههه يدغدغ!",
                Emotion.HAPPY to "هلا بيك!"
            )
            else -> listOf(
                Emotion.HAPPY to "هلا بيك، اشتقتلك.",
                Emotion.TEASING to "ما تتعب من اللمس؟ 😏",
                Emotion.GENTLE_SMILE to "أنا هنا، دائماً."
            )
        }
    )

    /** many quick taps in a row */
    fun tapSpam(): Pair<Emotion, String> = pick(listOf(
        Emotion.ANGRY to "كافي كافي! تعبتني!",
        Emotion.ANNOYED to "خلص! ما أحب هيج!",
        Emotion.TEASING to "هسه صرت أعاند عليك 😤"
    ))

    fun headphones(on: Boolean): Pair<Emotion, String> =
        if (on) Emotion.CURIOUS to "سماعات؟ شنو تسمع؟" else Emotion.NEUTRAL to "فصلت السماعات... رجع الهدوء."

    fun closenessName(level: Int): String = when (level) {
        0 -> "بداية التعارف"
        1 -> "أصدقاء"
        else -> "مقرّبون"
    }

    fun idle(hour: Int): Pair<Emotion, String> = when (hour) {
        in 5..10 -> pick(listOf(
            Emotion.HAPPY to "صباح الخير! شلونك اليوم؟",
            Emotion.GENTLE_SMILE to "اشرب مي أول شي بالصبح."
        ))
        in 11..16 -> pick(listOf(
            Emotion.CURIOUS to "تغديت؟ لا تنسى تاكل.",
            Emotion.TEASING to "شكو، ما عندك شغل؟ 😏"
        ))
        in 17..22 -> pick(listOf(
            Emotion.GENTLE_SMILE to "مساء الخير، شخبارك؟",
            Emotion.HAPPY to "خلصت يومك؟ تعال نسولف."
        ))
        else -> pick(listOf(
            Emotion.SLEEPY to "الوقت متأخر... ما تنام؟",
            Emotion.SLEEPY to "عيوني تعبانة، يلا ننام.",
            Emotion.SAD to "السهر يتعب، خذ راحتك."
        ))
    }

    fun start(): Pair<Emotion, String> = Emotion.HAPPY to "رجعت أشتغل! أنا هنا."
    fun welcomeBack(): Pair<Emotion, String> = Emotion.HAPPY to "رجعت! اشتقتلك."
    fun charging(): Pair<Emotion, String> = Emotion.HAPPY to "آه، شحنتني! شكراً."
    fun batteryLow(): Pair<Emotion, String> = Emotion.CRYING to "البطارية قاربت تخلص... شحن الجوال!"
    fun outfitAuto(label: String): Pair<Emotion, String> = Emotion.TEASING to "غيّرت ملابسي ($label) حسب الوقت. شلون؟"
}
