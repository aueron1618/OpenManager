/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.dex

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.filelist.ApkSignerHelper
import me.zhanghai.android.files.provider.archive.ArchiveWriteBack
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.provider.linux.SdCardAccess
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.theme.custom.OpenManagerPalette
import me.zhanghai.android.files.ui.ThemedFastScroller
import me.zhanghai.android.files.ui.applyEdgeToEdgeInsets
import me.zhanghai.android.files.ui.isUiAlive
import me.zhanghai.android.files.ui.tintNavigationIconLikeActions
import me.zhanghai.android.files.util.copyText
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.viewer.arsc.ArscOnlineTranslator
import me.zhanghai.android.files.viewer.arsc.ArscTranslationGuard
import me.zhanghai.android.files.viewer.translation.TranslationExchange
import me.zhanghai.android.files.viewer.translation.TranslationHost
import me.zhanghai.android.files.viewer.translation.TranslationWorkflow
import java.io.File
import java.util.Locale

/**
 * Translation mode of `classes.dex`, like the one of `resources.arsc`: the texts written in the
 * code instead of in the resources. Only the ones that look like text are listed at first (see
 * [DexTranslationFilter]), each with how many times and where the code uses it.
 *
 * The DEX files are copied when they are opened and every save starts from those copies, so a text
 * can be changed again or given back after saving, and a failed save leaves the original alone.
 */
class DexTranslationActivity : AppActivity() {

    private class LoadedDex(val path: Path, val scanned: DexTranslationEngine.ScannedDex) {
        /** What the file at [path] has translated now. */
        var applied: Map<String, String> = emptyMap()
    }

    private lateinit var palette: OpenManagerPalette
    private lateinit var paths: List<Path>
    private val workDir by lazy { File(File(cacheDir, WORK_DIR), System.nanoTime().toString()) }

    private lateinit var toolbar: Toolbar
    private var saveMenuItem: MenuItem? = null
    private lateinit var btnTargetLang: TextView
    private lateinit var etSearch: EditText
    private lateinit var chipText: TextView
    private lateinit var chipEverything: TextView
    private lateinit var chipAll: TextView
    private lateinit var chipUntranslated: TextView
    private lateinit var chipModified: TextView
    private lateinit var tvProgress: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvEmpty: TextView
    private lateinit var recyclerView: RecyclerView

    private var dexes: List<LoadedDex> = emptyList()
    private var allEntries: List<DexTranslationEngine.Entry> = emptyList()
    private var translatableCount = 0
    private var shownEntries: List<DexTranslationEngine.Entry> = emptyList()

    private var showsEverything = false
    private var filterMode = FILTER_ALL
    private var filterJob: Job? = null
    private var isSaving = false
    private var targetLang = defaultTargetLang()

    private val isModified: Boolean
        get() = allEntries.any { it.isEdited }

    private lateinit var workflow: TranslationWorkflow<DexTranslationEngine.Entry>
    private val host = object : TranslationHost<DexTranslationEngine.Entry> {
        override val shownItems: List<DexTranslationEngine.Entry>
            get() = shownEntries
        /** Only the strings of the chosen list: a dictionary may have "name", which is also a key. */
        override val allItems: List<DexTranslationEngine.Entry>
            get() = allEntries.filter { showsEverything || it.isTranslatable }

        override fun entryOf(item: DexTranslationEngine.Entry) = TranslationExchange.Entry(
            key = "${item.sampleClass}.${item.sampleMethod}",
            source = item.original,
            translation = if (item.isTranslated) item.translation else ""
        )

        override fun isTechnical(item: DexTranslationEngine.Entry): Boolean = !item.isTranslatable
        override fun isEdited(item: DexTranslationEngine.Entry): Boolean = item.isEdited
        override fun fit(source: String, text: String): String? =
            super.fit(source, DexTranslationEngine.keepEdges(source, text))

        override fun setTranslation(item: DexTranslationEngine.Entry, text: String) {
            item.translation = text
        }

        override fun onTranslationsChanged() = refreshFilter()

        override fun onSelectionChanged() {
            recyclerView.adapter?.notifyDataSetChanged()
        }

        override val documentName: String
            get() = fileTitle()
        override val sourceLabel: String
            get() = "dex"
        override val targetLabel: String
            get() = targetLang
        /** Several strings are used in the same method. */
        override val hasKeys: Boolean
            get() = false
        override val targetLang: String
            get() = this@DexTranslationActivity.targetLang

        override fun onTargetLangChosen(lang: String) = setTargetLang(lang)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = OpenManagerPalette.from(this)
        paths = intent.extraPathList
        if (paths.isEmpty()) {
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })
        workflow = TranslationWorkflow(this, palette, host)
        buildUi()
        load()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) workDir.deleteRecursively()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun defaultTargetLang(): String {
        val locale = Locale.getDefault()
        val region = if (locale.country.isEmpty()) "" else "-r${locale.country}"
        return ArscOnlineTranslator.qualifierToTranslateLang("-${locale.language}$region")
    }

    // -----------------------------------------------------------------------------------------
    // Screen
    // -----------------------------------------------------------------------------------------

    private fun buildUi() {
        toolbar = Toolbar(this).apply {
            setBackgroundColor(palette.toolbarBg)
            setTitleTextColor(palette.textPrimary)
            setSubtitleTextColor(palette.textSecondary)
            setNavigationIcon(R.drawable.arrow_back_icon_white_24dp)
            title = fileTitle()
            subtitle = getString(R.string.om_dex_trans_mode)
            minimumHeight = dp(56)
            tintNavigationIconLikeActions()
            setNavigationOnClickListener { handleBack() }
        }
        buildMenu()

        btnTargetLang = makePill(getString(R.string.om_arsc_trans_target_pill, targetLang)) {
            pickLanguage { setTargetLang(it) }
        }
        val languageRow = makeRow(
            btnTargetLang,
            makePill(getString(R.string.om_arsc_trans_auto_translate)) { workflow.showAutoTranslate() }
        )

        etSearch = EditText(this).apply {
            hint = getString(R.string.om_translation_search_hint)
            setSingleLine(true)
            textSize = 14f
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundRect(palette.screenBg, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
            doAfterTextChanged { refreshFilter() }
        }

        chipText = makePill("") { setShowsEverything(false) }
        chipEverything = makePill("") { setShowsEverything(true) }
        chipAll = makePill(getString(R.string.om_arsc_trans_filter_all)) { setFilterMode(FILTER_ALL) }
        chipUntranslated = makePill(getString(R.string.om_arsc_trans_filter_untranslated)) { setFilterMode(FILTER_UNTRANSLATED) }
        chipModified = makePill(getString(R.string.om_arsc_trans_filter_modified)) { setFilterMode(FILTER_MODIFIED) }
        tvProgress = TextView(this).apply {
            textSize = 12f
            setTextColor(palette.textSecondary)
            setPadding(dp(10), 0, dp(4), 0)
        }
        val warning = TextView(this).apply {
            text = getString(R.string.om_dex_trans_warning)
            textSize = 11.5f
            setTextColor(palette.textSecondary)
            setPadding(0, dp(8), 0, 0)
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.cardBg)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(languageRow)
            addView(etSearch)
            addView(makeRow(chipText, chipEverything))
            addView(makeRow(chipAll, chipUntranslated, chipModified, tvProgress))
            addView(warning)
        }

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@DexTranslationActivity)
            adapter = EntryAdapter()
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(24))
        }
        fun centered() = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
        )
        progressBar = ProgressBar(this)
        tvEmpty = TextView(this).apply {
            text = getString(R.string.arsc_empty_list)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(palette.textSecondary)
            setPadding(dp(24), 0, dp(24), 0)
            isVisible = false
        }
        val listContainer = FrameLayout(this)
        listContainer.addView(recyclerView)
        ThemedFastScroller.create(recyclerView)
        listContainer.addView(progressBar, centered())
        listContainer.addView(tvEmpty, centered())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.screenBg)
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(controls)
            addView(makeDivider(0))
            addView(workflow.selectionBar)
            addView(listContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        toolbar.applyEdgeToEdgeInsets(applyTop = true, applyHorizontal = true)
        recyclerView.applyEdgeToEdgeInsets(applyBottom = true, applyHorizontal = true)
        updateChips()
    }

    private fun fileTitle(): String {
        val first = paths.first()
        return if (first.isArchivePath) first.archiveFile.fileName.toString() else first.fileName.toString()
    }

    private fun roundRect(color: Int, radius: Int, stroke: Boolean = true) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke) setStroke(1, palette.dividerLineColor)
    }

    private fun makeDivider(margin: Int) = View(this).apply {
        setBackgroundColor(palette.dividerLineColor)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = margin }
    }

    /** [views] one beside the other, scrolled sideways when they do not fit. */
    private fun makeRow(vararg views: View) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(8) }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            for (view in views) addView(view)
        })
    }

    private fun makePill(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12.5f
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginEnd = dp(6) }
        stylePill(this, false)
        setOnClickListener { onClick() }
    }

    private fun stylePill(pill: TextView, selected: Boolean) {
        pill.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        pill.setTextColor(if (selected) palette.onAccentColor else palette.textPrimary)
        pill.background = roundRect(if (selected) palette.accentColor else palette.screenBg, 8, stroke = !selected)
    }

    private fun updateChips() {
        chipText.text = getString(R.string.om_dex_trans_scope_text, translatableCount)
        chipEverything.text = getString(R.string.om_dex_trans_scope_all, allEntries.size)
        stylePill(chipText, !showsEverything)
        stylePill(chipEverything, showsEverything)
        stylePill(chipAll, filterMode == FILTER_ALL)
        stylePill(chipUntranslated, filterMode == FILTER_UNTRANSLATED)
        stylePill(chipModified, filterMode == FILTER_MODIFIED)
    }

    private fun setShowsEverything(everything: Boolean) {
        showsEverything = everything
        workflow.clearSelection()
        updateChips()
        refreshFilter()
    }

    private fun setFilterMode(mode: Int) {
        filterMode = mode
        updateChips()
        refreshFilter()
    }

    private fun setTargetLang(lang: String) {
        targetLang = lang
        btnTargetLang.text = getString(R.string.om_arsc_trans_target_pill, lang)
    }

    private fun pickLanguage(onPicked: (String) -> Unit) {
        val languages = ArscOnlineTranslator.COMMON_TARGET_LANGS
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_arsc_trans_select_target_lang)
            .setItems(languages.map { it.second }.toTypedArray()) { _, which -> onPicked(languages[which].first) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun buildMenu() {
        val menu = toolbar.menu
        saveMenuItem = menu.add(Menu.NONE, MENU_SAVE, 1, R.string.save).apply {
            setIcon(R.drawable.save_icon_control_normal_24dp)
            icon?.setTint(palette.iconTint)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            isEnabled = false
        }
        workflow.addMenuItems(menu, 2)
        menu.add(Menu.NONE, MENU_UNDO, 5, R.string.om_arsc_trans_undo_all)
        toolbar.overflowIcon?.setTint(palette.iconTint)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_SAVE -> save()
                MENU_UNDO -> confirmUndo()
            }
            true
        }
    }

    // -----------------------------------------------------------------------------------------
    // List
    // -----------------------------------------------------------------------------------------

    private fun load() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    // Left by a session that Android ended.
                    val yesterday = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                    workDir.parentFile?.listFiles()?.forEach { if (it.lastModified() < yesterday) it.deleteRecursively() }
                    workDir.mkdirs()
                    val sources = paths.mapIndexed { i, path ->
                        ensureActive()
                        val copy = File(workDir, "$i.dex")
                        path.newInputStream().use { input -> copy.outputStream().use { input.copyTo(it) } }
                        copy to path.fileName.toString()
                    }
                    DexTranslationEngine.scan(sources) { ensureActive() }
                }
            }
            if (!isUiAlive) return@launch
            progressBar.isVisible = false
            result.onSuccess { scan ->
                dexes = paths.zip(scan.dexes) { path, scanned -> LoadedDex(path, scanned) }
                allEntries = scan.entries
                translatableCount = scan.entries.count { it.isTranslatable }
                if (scan.entries.isEmpty()) tvEmpty.setText(R.string.om_dex_trans_no_strings)
                updateChips()
                refreshFilter()
            }.onFailure { e ->
                MaterialAlertDialogBuilder(this@DexTranslationActivity)
                    .setTitle(R.string.om_dex_trans_mode)
                    .setMessage(getString(R.string.om_dex_load_error_format, e.message ?: e.toString()))
                    .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }
    }

    /** An app has tens of thousands of strings: they are searched away from the main thread. */
    private fun refreshFilter() {
        filterJob?.cancel()
        val query = etSearch.text.toString().trim()
        val everything = showsEverything
        val mode = filterMode
        val entries = allEntries
        filterJob = lifecycleScope.launch {
            val shown = withContext(Dispatchers.Default) {
                entries.filter { e ->
                    ensureActive()
                    (everything || e.isTranslatable) &&
                        when (mode) {
                            FILTER_UNTRANSLATED -> !e.isTranslated
                            FILTER_MODIFIED -> e.isEdited
                            else -> true
                        } &&
                        (query.isEmpty() || e.original.contains(query, true) ||
                            e.translation.contains(query, true) || e.sampleClass.contains(query, true))
                }
            }
            if (!isUiAlive) return@launch
            shownEntries = shown
            updateCounters()
            recyclerView.adapter?.notifyDataSetChanged()
        }
    }

    private fun updateCounters() {
        val inScope = if (showsEverything) allEntries.size else translatableCount
        val translated = allEntries.count { it.isTranslated && (showsEverything || it.isTranslatable) }
        val edited = allEntries.count { it.isEdited }
        val names = if (paths.size == 1) {
            paths.first().fileName.toString()
        } else {
            getString(R.string.om_dex_multi_title_format, paths.size)
        }
        toolbar.subtitle = getString(R.string.om_arsc_trans_subtitle_format, names, translated, inScope, edited)
        tvProgress.text = "${shownEntries.size}/$inScope"
        tvEmpty.isVisible = shownEntries.isEmpty() && !progressBar.isVisible
        saveMenuItem?.apply {
            isEnabled = !isSaving && edited > 0
            icon?.alpha = if (isEnabled) 255 else 110
        }
    }

    // -----------------------------------------------------------------------------------------
    // One string
    // -----------------------------------------------------------------------------------------

    private fun showEditDialog(entry: DexTranslationEngine.Entry) {
        val usage = TextView(this).apply {
            text = getString(R.string.om_dex_trans_used_format, entry.usageCount, entry.sampleClass, entry.sampleMethod) +
                if (paths.size > 1) "\n${entry.sampleDexName}" else ""
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(palette.textSecondary)
            setTextIsSelectable(true)
        }
        val source = TextView(this).apply {
            text = preview(entry.original, MAX_SOURCE_SHOWN)
            textSize = 14f
            setTextColor(palette.textPrimary)
            setTextIsSelectable(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundRect(palette.cardBg, 8)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) }
        }
        val input = EditText(this).apply {
            setText(entry.translation)
            hint = getString(R.string.om_arsc_trans_input_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 8
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textSecondary)
            setSelection(text.length)
        }
        val helpers = makeRow(
            makePill(getString(R.string.copy)) { clipboardManager.copyText(entry.original, this) },
            makePill(getString(R.string.om_arsc_trans_use_source)) {
                input.setText(entry.original)
                input.setSelection(input.text.length)
            },
            makePill(getString(R.string.om_editor_action_translate)) { translateWithApp(entry.original) }
        )
        val formatWarning = TextView(this).apply {
            textSize = 12f
            setTextColor(WARNING_COLOR)
            setPadding(0, dp(4), 0, 0)
        }
        val behaviorWarning = TextView(this).apply {
            text = getString(if (entry.isTranslatable) R.string.om_dex_trans_warning else R.string.om_dex_trans_technical_warning)
            textSize = 12f
            setTextColor(if (entry.isTranslatable) palette.textSecondary else WARNING_COLOR)
            setPadding(0, dp(6), 0, 0)
        }
        fun typed(): String {
            val text = DexTranslationEngine.keepEdges(entry.original, input.text.toString())
            return if (text.isBlank() || text == entry.original) "" else text
        }
        fun updateFormatWarning() {
            formatWarning.isVisible = DexTranslationEngine.changesFormat(entry.original, typed())
            formatWarning.text = getString(
                R.string.om_arsc_trans_placeholder_warning_format,
                ArscTranslationGuard.extractPlaceholders(entry.original).joinToString(" ")
            )
        }
        updateFormatWarning()
        input.doAfterTextChanged { updateFormatWarning() }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            for (view in listOf(usage, source, helpers, input, formatWarning, behaviorWarning)) addView(view)
        }
        fun accept() {
            entry.translation = typed()
            refreshFilter()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_dex_trans_mode)
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(android.R.string.ok) { _, _ -> accept() }
            .setNeutralButton(R.string.om_translation_ok_next) { _, _ ->
                // In the list as it was: with "Untranslated" this one leaves it now.
                val position = shownEntries.indexOf(entry)
                val rest = shownEntries.drop(position + 1)
                accept()
                (rest.firstOrNull { !it.isTranslated } ?: rest.firstOrNull())?.let { showEditDialog(it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
    }

    private fun translateWithApp(text: String) {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        runCatching { startActivity(Intent.createChooser(intent, getString(R.string.om_editor_action_translate))) }
            .onFailure { toast(getString(R.string.om_editor_action_no_app)) }
    }

    // -----------------------------------------------------------------------------------------
    // Save and leave
    // -----------------------------------------------------------------------------------------

    private fun confirmUndo() {
        if (!isModified) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_arsc_trans_undo_all)
            .setMessage(R.string.om_arsc_trans_undo_all_confirm)
            .setPositiveButton(R.string.om_translation_discard) { _, _ ->
                for (entry in allEntries) entry.translation = entry.savedTranslation
                refreshFilter()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun handleBack() {
        // Leaving would delete the files that are being written.
        if (isSaving) return
        if (!isModified) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_dex_unsaved_title)
            .setMessage(R.string.om_dex_unsaved_message)
            .setPositiveButton(R.string.save) { _, _ -> save(finishAfter = true) }
            .setNegativeButton(R.string.discard) { _, _ -> finish() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun save(finishAfter: Boolean = false) {
        if (isSaving || !isModified) return
        val unsafe = allEntries.count { it.isEdited && it.hasFormatWarning }
        if (unsafe == 0) {
            write(emptySet(), finishAfter)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_dex_trans_unsafe_title)
            .setMessage(getString(R.string.om_dex_trans_unsafe_message, unsafe))
            .setPositiveButton(R.string.om_dex_trans_unsafe_skip) { _, _ ->
                write(allEntries.filterTo(HashSet()) { it.isEdited && it.hasFormatWarning }, finishAfter)
            }
            .setNegativeButton(R.string.om_dex_trans_unsafe_save) { _, _ -> write(emptySet(), finishAfter) }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    /** Writes every translation but the new ones of [skipped], which stay as they were saved. */
    private fun write(skipped: Set<DexTranslationEngine.Entry>, finishAfter: Boolean) {
        val texts = allEntries.associateWith { if (it in skipped) it.savedTranslation else it.translation }
        val translations = HashMap<String, String>()
        for ((entry, text) in texts) if (text.isNotEmpty()) translations[entry.original] = text
        isSaving = true
        progressBar.isVisible = true
        updateCounters()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { writeDexes(translations) } }
            if (!isUiAlive) return@launch
            isSaving = false
            progressBar.isVisible = false
            result.onSuccess { apk ->
                for ((entry, text) in texts) entry.savedTranslation = text
                toast(getString(R.string.dex_save_success))
                when {
                    apk != null -> offerToSignApk(apk, finishAfter)
                    finishAfter -> finish()
                }
            }.onFailure { e ->
                Toast.makeText(
                    this@DexTranslationActivity, getString(R.string.om_error_format, e.message ?: e.toString()), Toast.LENGTH_LONG
                ).show()
            }
            refreshFilter()
        }
    }

    /** Writes the DEX files whose strings changed since the last save; the APK they are in, if any. */
    private fun writeDexes(translations: Map<String, String>): ArchiveWriteBack.AddResult? {
        class Change(val dex: LoadedDex, val texts: Map<String, String>, val file: File)

        val changes = dexes.mapIndexedNotNull { i, dex ->
            val texts = translations.filterKeys { it in dex.scanned.strings }
            if (texts == dex.applied) return@mapIndexedNotNull null
            val file = File(workDir, "$i.out.dex")
            DexTranslationEngine.translate(dex.scanned.file, texts, file)
            Change(dex, texts, file)
        }
        try {
            var apk: ArchiveWriteBack.AddResult? = null
            val (inArchives, loose) = changes.partition { ArchiveWriteBack.isSupported(it.dex.path) }
            for (group in inArchives.groupBy { it.dex.path.archiveFile }.values) {
                val written = ArchiveWriteBack.writeFiles(this, group.map { it.dex.path to it.file })
                if (written.isApk) apk = written
                for (change in group) change.dex.applied = change.texts
            }
            for (change in loose) {
                replaceFile(change.dex.path, change.file)
                change.dex.applied = change.texts
            }
            return apk
        } finally {
            for (change in changes) change.file.delete()
        }
    }

    private fun replaceFile(path: Path, file: File) {
        val target = if (path.isLinuxPath) path.toFile() else null
        if (target == null || (target.parentFile?.canWrite() != true && !SdCardAccess.isWritable(target))) {
            // Another provider, or a folder only root can change.
            path.newOutputStream().use { output -> file.inputStream().use { it.copyTo(output) } }
            return
        }
        // Whole beside it first: a full disk must not leave the DEX cut.
        val temp = SdCardAccess.stagingFileFor(target).let { File(it.parentFile, "${it.name}.tmp") }
        try {
            file.copyTo(temp, overwrite = true)
            SdCardAccess.replace(temp, target)
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private fun offerToSignApk(written: ArchiveWriteBack.AddResult, finishAfter: Boolean) {
        val names = written.names.singleOrNull() ?: getString(R.string.om_dex_multi_title_format, written.names.size)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.om_archive_saved_apk_title)
            .setMessage(getString(R.string.om_archive_saved_apk_message, names, written.archive.name))
            .setPositiveButton(R.string.om_archive_sign_now) { _, _ ->
                ApkSignerHelper.signApk(this, Paths.get(written.archive.absolutePath))
            }
            .setNegativeButton(R.string.close) { _, _ -> if (finishAfter) finish() }
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun preview(text: String, max: Int): String = if (text.length > max) text.take(max) + "…" else text

    // -----------------------------------------------------------------------------------------
    // Rows
    // -----------------------------------------------------------------------------------------

    private inner class EntryAdapter : RecyclerView.Adapter<EntryAdapter.ViewHolder>() {

        inner class ViewHolder(
            val container: LinearLayout,
            val tvUsage: TextView,
            val tvSource: TextView,
            val tvTarget: TextView
        ) : RecyclerView.ViewHolder(container)

        override fun getItemCount(): Int = shownEntries.size

        private fun line(size: Float) = TextView(this@DexTranslationActivity).apply {
            textSize = size
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.textSecondary)
            setPadding(0, dp(1), 0, dp(1))
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val usage = line(11.5f).apply {
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val source = line(14f)
            val target = line(15f)
            val container = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(9), dp(14), 0)
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                addView(usage)
                addView(source)
                addView(target)
                addView(makeDivider(dp(8)))
            }
            return ViewHolder(container, usage, source, target)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val entry = shownEntries[position]
            val warns = entry.hasFormatWarning
            holder.tvUsage.text = (if (warns) "⚠ " else "") +
                "${entry.usageCount}× · ${entry.sampleClass.substringAfterLast('.')}.${entry.sampleMethod}"
            holder.tvUsage.setTextColor(if (warns) WARNING_COLOR else palette.textSecondary)
            holder.tvSource.text = preview(entry.original, MAX_ROW_TEXT)
            holder.tvSource.setTextColor(if (entry.isTranslated) palette.textSecondary else palette.textPrimary)
            holder.tvTarget.isVisible = entry.isTranslated
            holder.tvTarget.text = preview(entry.translation, MAX_ROW_TEXT)
            holder.tvTarget.setTextColor(palette.textPrimary)
            holder.tvTarget.typeface = if (entry.isEdited) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            holder.container.setBackgroundColor(
                when {
                    entry.isEdited -> if (palette.isDark) 0x2400C853 else 0x1A00C853
                    entry.isTranslated -> if (palette.isDark) 0x1000C853 else 0x0C00C853
                    else -> 0
                }
            )
            workflow.bindRow(holder.container, entry) { if (!isSaving) showEditDialog(entry) }
        }
    }

    companion object {
        private const val WORK_DIR = "dex_translate"
        private const val WARNING_COLOR = 0xFFFFA000.toInt()
        private const val MAX_ROW_TEXT = 300
        private const val MAX_SOURCE_SHOWN = 4000

        private const val FILTER_ALL = 0
        private const val FILTER_UNTRANSLATED = 1
        private const val FILTER_MODIFIED = 2

        private const val MENU_SAVE = 1
        private const val MENU_UNDO = 5
    }
}
