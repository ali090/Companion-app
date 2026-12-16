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
