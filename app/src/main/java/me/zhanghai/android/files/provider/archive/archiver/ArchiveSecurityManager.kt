/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import me.zhanghai.android.libarchive.Archive

object ArchiveSecurityManager {
    private val formats = ArchiveMagic.entries.mapNotNull { it.format }.distinct()

    /** Register bidders rather than forcing a parser: even the magic match must validate its input. */
    internal fun configureSecureFormats(archive: Long, probe: ArchiveFormatFallback) {
        val filter = probe.magic.filter
        when {
            // RPM wraps a CPIO payload whose compressor is chosen by the package producer.
            probe.magic == ArchiveMagic.RPM -> Archive.readSupportFilterAll(archive)
            // Retry a false filter signature against the original bytes, without that decoder.
            filter != null && probe.rejected != probe.magic -> Archive.readSupportFilterByCode(archive, filter)
            filter == null && (probe.magic.format == null || probe.alternatives) ->
                Archive.readSupportFilterAll(archive)
        }
        for (format in formats) {
            if (!probe.accepts(format)) continue
            if (format == Archive.FORMAT_RAR_V5 && !ArchiveSecurityPreferences.isRar5Enabled()) continue
            Archive.readSupportFormatByCode(archive, format)
        }
        if (probe.allowRaw) {
            Archive.readSupportFormatEmpty(archive)
            Archive.readSupportFormatRaw(archive)
        }
    }
}
