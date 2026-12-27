package com.aram.nexora

/**
 * هدف «أحدث رسالة»: آخر عنصر بإزاحة قصوى، فيلتصق أسفل آخر رسالة
 * بأسفل الشاشة. التمرير المتحرك بإزاحة صفر كان يتوقف قبل النهاية
 * عند استبدال snapshot للأحداث أثناء الحركة.
 */
object LatestScroll {
    fun targetIndex(size: Int): Int = if (size <= 0) -1 else size - 1
    const val TARGET_OFFSET: Int = Int.MAX_VALUE
}
