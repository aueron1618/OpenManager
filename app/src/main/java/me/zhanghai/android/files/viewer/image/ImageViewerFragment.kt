/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import dev.chrisbanes.insetter.applySystemWindowInsetsToPadding
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.ImageViewerFragmentBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.fileaction.ArchivePasswordDialogActivity
import me.zhanghai.android.files.fileaction.ArchivePasswordDialogFragment
import me.zhanghai.android.files.provider.archive.ArchivePageCache
import me.zhanghai.android.files.provider.archive.ArchiveShareHelper
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.ui.DepthPageTransformer
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.util.UriListCodec
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.createSendImageIntent
import me.zhanghai.android.files.util.createSendStreamIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.LongPathLists
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.longPathList
import me.zhanghai.android.files.util.putLongPathList
import me.zhanghai.android.files.util.finish
import me.zhanghai.android.files.util.getState
import me.zhanghai.android.files.util.mediumAnimTime
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.putState
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.viewer.video.VideoPlayerActivity
import me.zhanghai.android.systemuihelper.SystemUiHelper
import java.io.IOException
import java.util.UUID

class ImageViewerFragment : Fragment(), ConfirmDeleteDialogFragment.Listener {
    private val args by args<Args>()
    /**
     * The folder's images come from the activity's intent, which the system already keeps. They
     * used to be copied into the fragment's arguments and saved state too: with 1,000 images that
     * state reached ~2 MB and Android closed the app when it went to the background (a screenshot
     * was enough), with TransactionTooLargeException.
     */
    private val argsPaths by lazy {
        val intent = requireActivity().intent
        // Over 1,000 they are not in the intent, but in memory.
        intent.longPathList ?: intent.extraPathList
    }

    /** Where a selection too long for an intent or a saved state is kept in memory. */
    private var selectionKey = UUID.randomUUID().toString()

    /** What was on screen when the system closed the app, which had the whole list in memory. */
    private var restoredUri: String? = null

    private lateinit var paths: MutableList<Path>

    private val removedUris = mutableListOf<String>()

    private val selectedUris = LinkedHashSet<String>()

    private var selectMenuItem: MenuItem? = null
    private var selectAllMenuItem: MenuItem? = null
    private var clearSelectionMenuItem: MenuItem? = null

    private lateinit var binding: ImageViewerFragmentBinding

    private lateinit var systemUiHelper: SystemUiHelper

    private lateinit var adapter: ImageViewerAdapter

    private lateinit var archivePages: ArchivePageCache

    private lateinit var videoPlayer: GalleryVideoPlayer

    /** The video that was on screen when the gallery was hidden or recreated. */
    private var hiddenVideo: GalleryVideoPlayer.Snapshot? = null

    /** The video player, with its own gestures; it comes back to the same page of the gallery. */
    private val videoPlayerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onVideoPlayerClosed(it)
        }

    private var isAskingPassword = false
    private var isPasswordDeclined = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Only the deleted/selected images are saved, as URIs: a few bytes instead of the whole list.
        val state = savedInstanceState?.getState<State>()
        archivePages = ArchivePageCache(
            requireContext(), state?.archivePagesName ?: UUID.randomUUID().toString()
        )
        state?.removedUris?.let { removedUris += UriListCodec.decode(it) }
        val removed = removedUris.toSet()
        paths = if (removed.isEmpty()) {
            argsPaths.toMutableList()
        } else {
            argsPaths.filterNot { it.toUri().toString() in removed }.toMutableList()
        }
        state?.selectionKey?.let { key ->
            selectionKey = key
            LongPathLists.get(key)?.mapTo(selectedUris) { it.toUri().toString() }
        }
        restoredUri = state?.currentUri
        state?.selectedUris?.takeIf { state.selectionKey == null }?.let { savedSelected ->
            val validUris = paths.mapTo(HashSet()) { it.toUri().toString() }
            selectedUris += UriListCodec.decode(savedSelected).filter { it in validUris }
        }
        state?.videoUri?.let { uri ->
            hiddenVideo = paths.find { it.toUri().toString() == uri }?.let {
                GalleryVideoPlayer.Snapshot(it, state.videoPositionMs, state.isVideoPlaying)
            }
        }

        setHasOptionsMenu(true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        ImageViewerFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        if (paths.isEmpty()) {
            // TODO: Show a toast.
            finish()
            return
        }

        val activity = activity as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        // Our app bar will draw the status bar background.
        activity.window.statusBarColor = Color.TRANSPARENT
        binding.appBarLayout.applySystemWindowInsetsToPadding(left = true, top = true, right = true)
        videoPlayer = GalleryVideoPlayer(
            activity, { if (isResumed) systemUiHelper.hide() }, { openVideoPlayer(it) }
        )
        systemUiHelper = SystemUiHelper(
            activity, SystemUiHelper.LEVEL_IMMERSIVE, SystemUiHelper.FLAG_IMMERSIVE_STICKY
        ) { visible: Boolean ->
            binding.appBarLayout.animate()
                .alpha(if (visible) 1f else 0f)
                .translationY(if (visible) 0f else -binding.appBarLayout.bottom.toFloat())
                .setDuration(mediumAnimTime.toLong())
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
            videoPlayer.setChromeVisible(visible)
        }
        // This will set up window flags.
        systemUiHelper.show()
        adapter = ImageViewerAdapter(
            viewLifecycleOwner, archivePages, videoPlayer, { resolvePasswordFailure(it) }
        ) { systemUiHelper.toggle() }.apply { replace(paths) }
        binding.viewPager.apply {
            // 1 is the default for the old androidx.viewpager.widget.ViewPager.
            offscreenPageLimit = 1
            adapter = this@ImageViewerFragment.adapter
            // ViewPager saves its position and will restore it later.
            setCurrentItem(args.position, false)
            setPageTransformer(DepthPageTransformer)
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    // The page of the video has been left.
                    if (videoPlayer.path != null && videoPlayer.path != currentPath) videoPlayer.release()
                    updateTitle()
                    resolvePasswordFailure()
                }
            })
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)

        if (paths.isEmpty()) {
            // We did finish the activity in onActivityCreated(), however we will still be called
            // here before the activity is actually finished.
            return
        }

        restoredUri?.let { uri ->
            restoredUri = null
            // The list may be shorter than the one whose position the pager saved.
            val index = paths.indexOfFirst { it.toUri().toString() == uri }
            if (index >= 0) binding.viewPager.setCurrentItem(index, false)
        }
        updateTitle()
        updateActivityResult()
    }

    override fun onResume() {
        super.onResume()

        if (isAskingPassword) {
            isAskingPassword = false
            // Unless there is a new one now, which is seen below.
            isPasswordDeclined = true
        }
        resolvePasswordFailure()
        hiddenVideo?.let {
            hiddenVideo = null
            if (paths.isNotEmpty() && this::adapter.isInitialized) {
                adapter.pendingVideo = it
                adapter.playPendingVideo()
            }
        }
    }

    override fun onStop() {
        super.onStop()

        if (this::videoPlayer.isInitialized) {
            // Frees the decoder. After a rotation the video goes on, after anything else it waits.
            hiddenVideo = videoPlayer.snapshot(requireActivity().isChangingConfigurations) ?: hiddenVideo
            videoPlayer.release()
        }
        archivePages.releaseReader()
    }

    override fun onDestroyView() {
        super.onDestroyView()

        if (this::videoPlayer.isInitialized) videoPlayer.release()
    }

    override fun onDestroy() {
        super.onDestroy()

        // Otherwise (a rotation) the next one goes on with the same copies.
        if (requireActivity().isFinishing) archivePages.clear()
    }

    /** Asks for the password the page on screen needs, once, or loads it with the one just given. */
    private fun resolvePasswordFailure(isTapped: Boolean = false) {
        if (!isResumed || paths.isEmpty()) return
        if (isTapped) isPasswordDeclined = false
        val failure = adapter.getPasswordFailure(currentPath) ?: return
        if (failure.hasNewPassword) {
            isPasswordDeclined = false
            // Not while the pager is laying out its pages.
            binding.viewPager.post { adapter.retryPasswordFailures() }
        } else if (!isPasswordDeclined && !isAskingPassword) {
            // Once: the next page can fail before the dialog has paused this one.
            isAskingPassword = true
            startActivitySafe(
                ArchivePasswordDialogActivity::class.createIntent()
                    .putArgs(ArchivePasswordDialogFragment.Args(failure.path) {})
            )
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        // Called before onStop() or after it, depending on the version of Android.
        val video = (if (this::videoPlayer.isInitialized) {
            videoPlayer.snapshot(requireActivity().isChangingConfigurations)
        } else {
            null
        }) ?: hiddenVideo
        val isLongSelection = selectedUris.size > LongPathLists.INTENT_SIZE_MAX
        val isLongList = argsPaths.size > LongPathLists.INTENT_SIZE_MAX
        outState.putState(
            State(
                UriListCodec.encode(removedUris),
                UriListCodec.encode(if (isLongSelection) emptyList() else selectedUris),
                if (isLongSelection) LongPathLists.keep(selectedPaths(), selectionKey) else null,
                if (isLongList && this::binding.isInitialized) {
                    paths.getOrNull(binding.viewPager.currentItem)?.toUri()?.toString()
                } else {
                    null
                },
                archivePages.name, video?.path?.toUri()?.toString(), video?.positionMs ?: 0,
                video?.isPlaying ?: false
            )
        )
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)

        inflater.inflate(R.menu.image_viewer, menu)
        selectMenuItem = menu.findItem(R.id.action_select)
        selectAllMenuItem = menu.findItem(R.id.action_select_all)
        menu.findItem(R.id.action_delete).isVisible = ImageViewerActions.canDelete(paths)
        clearSelectionMenuItem = menu.findItem(R.id.action_clear_selection)
        updateSelectionUi()
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)

        updateSelectionUi()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_select -> {
                toggleSelectCurrent()
                true
            }
            R.id.action_select_all -> {
                selectAll()
                true
            }
            R.id.action_clear_selection -> {
                clearSelection()
                true
            }
            R.id.action_delete -> {
                confirmDelete()
                true
            }
            R.id.action_share -> {
                share()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun toggleSelectCurrent() {
        if (paths.isEmpty()) return
        val uri = currentPath.toUri().toString()
        if (!selectedUris.add(uri)) {
            selectedUris.remove(uri)
        }
        updateActivityResult()
        updateTitle()
    }

    private fun selectAll() {
        for (path in paths) {
            selectedUris.add(path.toUri().toString())
        }
        updateActivityResult()
        updateTitle()
    }

    private fun clearSelection() {
        if (selectedUris.isEmpty()) return
        selectedUris.clear()
        updateActivityResult()
        updateTitle()
    }

    private fun selectedPaths(): List<Path> =
        if (selectedUris.isEmpty()) {
            emptyList()
        } else {
            paths.filter { it.toUri().toString() in selectedUris }
        }

    private fun updateActivityResult() {
        val selected = selectedPaths()
        if (selected.isNotEmpty()) {
            requireActivity().setResult(
                Activity.RESULT_OK,
                Intent().apply {
                    if (selected.size > LongPathLists.INTENT_SIZE_MAX) {
                        putLongPathList(selected, selectionKey)
                    } else {
                        extraPathList = selected
                    }
                }
            )
        } else {
            requireActivity().setResult(Activity.RESULT_CANCELED, null)
        }
    }

    private fun updateSelectionUi() {
        val hasCurrent = paths.isNotEmpty() &&
            this::binding.isInitialized &&
            binding.viewPager.currentItem in paths.indices
        val isCurrentSelected = hasCurrent && currentPath.toUri().toString() in selectedUris
        selectMenuItem?.apply {
            setIcon(
                if (isCurrentSelected) {
                    R.drawable.ic_check_box_control_normal_24dp
                } else {
                    R.drawable.ic_check_box_outline_blank_control_normal_24dp
                }
            )
            setTitle(if (isCurrentSelected) R.string.image_viewer_unselect else R.string.image_viewer_select)
            isVisible = hasCurrent
        }
        selectAllMenuItem?.isVisible = paths.size > 1 && selectedUris.size < paths.size
        clearSelectionMenuItem?.isVisible = selectedUris.isNotEmpty()
    }

    private fun confirmDelete() {
        val selected = selectedPaths()
        if (selected.size > 1) {
            ConfirmDeleteDialogFragment.show(
                selected.first(), selected.size, this, selected.any { it.isGalleryVideo }
            )
        } else {
            ConfirmDeleteDialogFragment.show(selected.singleOrNull() ?: currentPath, 1, this)
        }
    }

    override fun delete(path: Path) {
        val targets = if (selectedUris.isNotEmpty()) {
            selectedPaths().ifEmpty { listOf(path) }
        } else {
            listOf(path)
        }
        if (videoPlayer.path in targets) videoPlayer.release()
        val deletedPaths = mutableListOf<Path>()
        for (target in targets) {
            try {
                target.delete()
                deletedPaths.add(target)
            } catch (e: IOException) {
                e.printStackTrace()
                showToast(e.toString())
            }
        }
        removePages(deletedPaths)
    }

    /** Takes out the pages of files that are gone. */
    private fun removePages(deletedPaths: List<Path>) {
        if (deletedPaths.isEmpty()) return
        val deletedUris = deletedPaths.mapTo(HashSet()) { it.toUri().toString() }
        paths.removeAll(deletedPaths)
        removedUris += deletedUris
        selectedUris.removeAll(deletedUris)
        updateActivityResult()
        if (paths.isEmpty()) {
            finish()
            return
        }
        adapter.replace(paths)
        // ViewPager only asynchronously sets current item to 0, which isn't a desirable behavior
        // for us and will make updateTitle() crash for index out of bounds.
        if (binding.viewPager.currentItem > paths.lastIndex) {
            binding.viewPager.currentItem = paths.lastIndex
        }
        updateTitle()
        // Work around blank screen due to ViewPager2.PageTransformer not being called (and thus the
        // next item keeps its 0 alpha) when we have offscreenPageLimit = 1.
        binding.viewPager.doOnPreDraw { binding.viewPager.requestTransform() }
    }

    private fun openVideoPlayer(path: Path) {
        val positionMs = videoPlayer.snapshot(false)?.takeIf { it.path == path }?.positionMs
            ?: videoPlayer.savedPosition(path)
        val videos = paths.filter { it.isGalleryVideo }
        val intent = VideoPlayerActivity.intentWithPlaylist(requireContext(), path, videos, positionMs)
        try {
            videoPlayerLauncher.launch(intent)
        } catch (e: Exception) {
            e.printStackTrace()
            startActivitySafe(intent)
        }
    }

    private fun onVideoPlayerClosed(result: ActivityResult) {
        if (paths.isEmpty() || !this::videoPlayer.isInitialized) return
        VideoPlayerActivity.returnedPosition(result.data)?.let { (path, positionMs) ->
            videoPlayer.setSavedPosition(path, positionMs)
            hiddenVideo?.takeIf { it.path == path }?.let {
                hiddenVideo = GalleryVideoPlayer.Snapshot(path, positionMs, false)
            }
        }
        if (result.resultCode == Activity.RESULT_OK) {
            // The videos marked there with Select.
            val validUris = paths.mapTo(HashSet()) { it.toUri().toString() }
            result.data?.extraPathList.orEmpty().map { it.toUri().toString() }
                .filterTo(selectedUris) { it in validUris }
            updateActivityResult()
            updateTitle()
        }
        // It can delete videos too.
        val videos = paths.filter { it.isLinuxPath && it.isGalleryVideo }
        viewLifecycleOwner.lifecycleScope.launch {
            val deletedPaths = withContext(Dispatchers.IO) { videos.filter { Files.notExists(it) } }
            if (hiddenVideo?.path in deletedPaths) hiddenVideo = null
            removePages(deletedPaths)
        }
    }

    private fun updateTitle() {
        val path = currentPath
        requireActivity().title = path.fileName.toString()
        val size = paths.size
        val selectedCount = selectedUris.size
        binding.toolbar.subtitle = when {
            size > 1 && selectedCount > 0 -> getString(
                R.string.image_viewer_subtitle_selected_format,
                binding.viewPager.currentItem + 1,
                size,
                selectedCount
            )
            size > 1 -> getString(
                R.string.image_viewer_subtitle_format, binding.viewPager.currentItem + 1, size
            )
            selectedCount > 0 -> getString(R.string.image_viewer_selected_count_format, selectedCount)
            else -> null
        }
        updateSelectionUi()
    }

    private fun share() {
        val selected = selectedPaths()
        val shared = selected.ifEmpty { listOf(currentPath) }
        if (ImageViewerActions.sharesCopies(shared)) {
            shareFromArchive(shared)
            return
        }
        if (selected.size > 1) {
            val intent = selected.map { it.fileProviderUri }
                .createSendStreamIntent(selected.mapTo(LinkedHashSet()) { it.shareMimeType })
            startActivitySafe(intent)
            return
        }
        val path = selected.singleOrNull() ?: currentPath
        val uri = path.fileProviderUri
        val intent = (if (path.isGalleryVideo) {
            uri.createSendStreamIntent(path.shareMimeType)
        } else {
            uri.createSendImageIntent()
        })
            .apply { extraPath = path }
        // The phone's own share sheet (Huawei Share, Quick Share…), not Android's generic one.
        startActivitySafe(intent)
    }

    private val Path.shareMimeType: MimeType
        get() = if (isGalleryVideo) VIDEO_ANY else MimeType.IMAGE_ANY

    private fun shareFromArchive(paths: List<Path>) {
        if (paths.size > ArchiveShareHelper.MAX_SHARE_FILES) {
            showToast(R.string.om_share_too_many_files)
            return
        }
        showToast(R.string.om_share_preparing_archive)
        viewLifecycleOwner.lifecycleScope.launch {
            val copies = try {
                archivePages.stageForShare(paths, MimeType.IMAGE_ANY)
            } catch (e: Exception) {
                ensureActive()
                e.printStackTrace()
                showToast(
                    getString(
                        R.string.om_share_archive_failed_format, e.message ?: e.javaClass.simpleName
                    )
                )
                return@launch
            }
            val uris = copies.map { it.fileProviderUri }
            startActivitySafe(
                uris.singleOrNull()?.createSendImageIntent()
                    ?: uris.createSendStreamIntent(listOf(MimeType.IMAGE_ANY))
            )
        }
    }

    private val currentPath: Path
        get() = paths[binding.viewPager.currentItem]

    @Parcelize
    class Args(val position: Int) : ParcelableArgs

    @Parcelize
    private class State(
        val removedUris: ByteArray,
        val selectedUris: ByteArray,
        val selectionKey: String?,
        val currentUri: String?,
        val archivePagesName: String,
        val videoUri: String?,
        val videoPositionMs: Long,
        val isVideoPlaying: Boolean
    ) : ParcelableState

    companion object {
        private val VIDEO_ANY = "video/*".asMimeType()
    }
}
