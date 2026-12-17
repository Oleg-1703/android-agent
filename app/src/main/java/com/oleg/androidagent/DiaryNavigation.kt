package com.oleg.androidagent

internal object DiaryNavigation {
    fun existingEntry(packageName: String?, ids: Set<String>) = packageName == "com.fatsecret.android" &&
        ids.containsAll(setOf("food_info_root", "fem_save_btn", "fem_delete_btn"))

    fun returnToDiary(backIfNeeded: () -> Boolean, waitForDiary: () -> Unit) {
        repeat(3) {
            if (!backIfNeeded()) return
            waitForDiary()
        }
    }

    fun awaitScroll(previous: Long, sequence: () -> Long, sleep: (Long) -> Unit) {
        repeat(10) {
            if (sequence() > previous) return
            sleep(100)
        }
        require(sequence() > previous) {
            "FatSecret не подтвердил новые границы списка. Проверь результат вручную."
        }
    }
}
