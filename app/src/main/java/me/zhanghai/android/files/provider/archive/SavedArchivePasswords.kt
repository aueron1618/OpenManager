package me.zhanghai.android.files.provider.archive

/** Never retry a saved password already submitted for this archive, including manual inputs. */
internal fun nextSavedPassword(saved: List<String>, attempted: List<String>): String? =
    saved.firstOrNull { it.isNotEmpty() && it !in attempted }
