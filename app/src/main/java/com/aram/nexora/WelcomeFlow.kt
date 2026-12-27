package com.aram.nexora

/**
 * قرار شاشة الترحيب الدائمة عند كل فتح.
 *
 * رمز اقتران محفوظ: ترحيب فقط، بلا خانة ولا زر ربط، ثم انتقال
 * تلقائي لغرفة المراقبة بعد مهلة قصيرة أو بلمسة. لا رمز: تظهر
 * خانة الرمز وزر الربط كما كانت.
 */
object WelcomeFlow {
    const val AUTO_ENTER_DELAY_MS = 2_000L

    enum class Screen { WELCOME_AUTO_ENTER, PAIRING_FORM }

    fun screenFor(savedCode: String?): Screen =
        if (savedCode.isNullOrBlank()) Screen.PAIRING_FORM
        else Screen.WELCOME_AUTO_ENTER
}
