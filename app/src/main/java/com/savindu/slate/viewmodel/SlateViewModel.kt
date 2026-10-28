package com.savindu.slate.viewmodel

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.BoardSnapshot
import com.savindu.slate.model.DefaultFavourites
import com.savindu.slate.model.DriveSyncUiState
import com.savindu.slate.model.EraserMode
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.SlateSummary
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.ToolPreset
import com.savindu.slate.model.ToolType
import com.savindu.slate.sync.DriveSyncEngine
import com.savindu.slate.ui.canvas.StrokeRenderer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

enum class ActivePopover {
    NONE,
    PEN,
    ERASER,
    HIGHLIGHTER,
    TEXT,
    IMPORT_MENU,
    SHARE_MENU
}

data class HomeUiState(
    val slates: List<SlateSummary> = emptyList(),
    val isLoading: Boolean = true,
    val isPullRefreshing: Boolean = false,
    val darkMode: Boolean = false,
    val handDrawEnabled: Boolean = false,
    val driveSync: DriveSyncUiState = DriveSyncUiState(),
    val isSharingCollaborator: Boolean = false,
    val toastMessage: String? = null
)

data class BoardUiState(
    val slateId: String = "",
    val title: String = "Untitled Slate",
    val strokes: List<StrokeItem> = emptyList(),
    val texts: List<TextBoxItem> = emptyList(),
    val images: List<PlacedImageItem> = emptyList(),
    val activeTool: ToolType = ToolType.PEN,
    val activePopover: ActivePopover = ActivePopover.NONE,

    // Pen settings
    val penColor: Long = 0xFF181C24L,
    val penSize: Float = 5f,
    val penOpacity: Float = 1f,

    // Highlighter settings (flat/chisel tip, default ~40% opacity)
    val highlighterColor: Long = 0xFFF59E0BL,
    val highlighterSize: Float = 24f,
    val highlighterOpacity: Float = 0.40f,

    // Eraser settings
    val eraserSize: Float = 28f,
    val eraserMode: EraserMode = EraserMode.AREA,

    // Text settings
    val textColor: Long = 0xFF181C24L,
    val textSize: Float = 22f,

    // Favourites (3 slots)
    val favourites: List<ToolPreset> = DefaultFavourites,
    val activeFavouriteIndex: Int = 0,

    // Selection & live state
    val selectedTextId: String? = null,
    val editingTextId: String? = null,
    val selectedImageId: String? = null,
    val isActivelyDrawing: Boolean = false,
    val fingerDraws: Boolean = false,

    // Viewport pan & zoom
    val zoomScale: Float = 1f,
    val panOffset: Offset = Offset.Zero,

    // History flags
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,

    // Drive Sync & Collaboration state
    val driveSync: DriveSyncUiState = DriveSyncUiState(),
    val isSharingCollaborator: Boolean = false,

    // Feedback indicators
    val showSavedBadge: Boolean = false,
    val toastMessage: String? = null,
    val isExporting: Boolean = false
)

class SlateViewModel(application: Application) : AndroidViewModel(application) {

    private val syncEngine = DriveSyncEngine.getInstance(application.applicationContext)
    val repository: SlateRepository = syncEngine.repository

    private val _homeState = MutableStateFlow(HomeUiState())
    val homeState: StateFlow<HomeUiState> = _homeState.asStateFlow()

    private val _boardState = MutableStateFlow(BoardUiState())
    val boardState: StateFlow<BoardUiState> = _boardState.asStateFlow()

    private val undoStack = ArrayDeque<BoardSnapshot>()
    private val redoStack = ArrayDeque<BoardSnapshot>()
    private val sessionDeletedItemIds = LinkedHashMap<String, Long>()
    private var openDocVersion: Long = 1L
    private var openDocTitleUpdatedAt: Long = 0L

    private var lineEraseSnapshotCaptured = false
    private var isDirty = false
    private var autoSaveJob: Job? = null
    private var collabPollJob: Job? = null
    private var savedBadgeJob: Job? = null
    private var toastJob: Job? = null
    private var homeToastJob: Job? = null

    init {
        viewModelScope.launch {
            val prefs = repository.loadPreferences()
            val isDark = prefs.darkModeOverride ?: false
            _homeState.update {
                it.copy(
                    darkMode = isDark,
                    handDrawEnabled = prefs.handDrawEnabled
                )
            }
            _boardState.update { state ->
                val defaultInk = if (isDark) 0xFFF4F7FCL else 0xFF181C24L
                state.copy(
                    favourites = prefs.favourites,
                    activeFavouriteIndex = prefs.activeFavouriteIndex,
                    fingerDraws = prefs.handDrawEnabled,
                    penColor = defaultInk,
                    textColor = defaultInk
                )
            }
            refreshSlates()
        }

        // Observe Google Drive Sync UI State
        viewModelScope.launch {
            syncEngine.uiState.collect { driveUi ->
                _homeState.update { it.copy(driveSync = driveUi) }
                _boardState.update { it.copy(driveSync = driveUi) }
            }
        }

        // Observe Drive Sync events (subtle glass toasts & remote slate list updates)
        viewModelScope.launch {
            syncEngine.syncEvents.collect { event ->
                when (event) {
                    is DriveSyncEngine.SyncNotice.LocalSlatesUpdated -> {
                        refreshSlates()
                    }
                    is DriveSyncEngine.SyncNotice.Toast -> {
                        showHomeToast(event.message)
                        showToast(event.message)
                    }
                }
            }
        }
    }

    fun refreshSlates() {
        viewModelScope.launch {
            val list = repository.listSlates()
            _homeState.update { it.copy(slates = list, isLoading = false) }
        }
    }

    /**
     * Called when returning to HomeScreen so remote Drive changes are reconciled immediately.
     */
    fun onHomeScreenReturned() {
        refreshSlates()
        if (_homeState.value.driveSync.isSignedIn) {
            syncEngine.requestBackgroundSync(emitToastOnError = false)
        }
    }

    /**
     * Pull-to-refresh handler on HomeScreen: syncs Drive (if signed in) and reloads slates.
     */
    fun pullToRefreshHome() {
        if (_homeState.value.isPullRefreshing) return
        viewModelScope.launch {
            _homeState.update { it.copy(isPullRefreshing = true) }
            if (_homeState.value.driveSync.isSignedIn) {
                syncEngine.syncAll(emitToastOnError = true)
            } else {
                delay(280L)
            }
            val list = repository.listSlates()
            _homeState.update { it.copy(slates = list, isLoading = false, isPullRefreshing = false) }
        }
    }

    // --- Google Drive Sign-In, Scope Toggle, Sync Now & Collaboration ---

    fun startDriveSignIn(
        activity: Activity,
        forceDriveFileScope: Boolean? = null,
        onLaunchConsent: (PendingIntent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.startSignInOrScopeAuth(activity, forceDriveFileScope)
            if (outcome is DriveSyncEngine.InteractiveAuthOutcome.LaunchConsentSheet) {
                onLaunchConsent(outcome.pendingIntent)
            }
        }
    }

    fun handleDriveConsentResult(
        data: Intent?,
        onLaunchConsent: (PendingIntent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.completeConsentIntent(data)
            if (outcome is DriveSyncEngine.InteractiveAuthOutcome.LaunchConsentSheet) {
                onLaunchConsent(outcome.pendingIntent)
            }
        }
    }

    fun toggleDriveFileScope(
        activity: Activity?,
        enabled: Boolean,
        onLaunchConsent: (PendingIntent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.setUseDriveFileScope(activity, enabled)
            if (outcome is DriveSyncEngine.InteractiveAuthOutcome.LaunchConsentSheet) {
                onLaunchConsent(outcome.pendingIntent)
            }
        }
    }

    fun triggerManualDriveSync(activity: Activity?, onLaunchConsent: (PendingIntent) -> Unit) {
        val drive = _homeState.value.driveSync
        if (!drive.isSignedIn) {
            if (activity != null) {
                startDriveSignIn(activity, null, onLaunchConsent)
            }
            return
        }
        viewModelScope.launch {
            // Check if silent token still valid; if re-consent needed and activity present, prompt cleanly
            val token = syncEngine.authManager.getValidAccessToken(
                useDriveFileScope = drive.useDriveFileScope,
                signedInEmail = drive.signedInEmail
            )
            if (token == null && activity != null && syncEngine.isNetworkConnected()) {
                startDriveSignIn(activity, drive.useDriveFileScope, onLaunchConsent)
            } else {
                syncEngine.requestBackgroundSync(emitToastOnError = true)
            }
        }
    }

    fun signOutDrive() {
        viewModelScope.launch {
            syncEngine.signOut()
        }
    }

    fun shareSlateWithCollaborator(
        slateId: String,
        collaboratorEmail: String,
        onSuccess: () -> Unit = {}
    ) {
        if (_boardState.value.isSharingCollaborator || _homeState.value.isSharingCollaborator) return
        viewModelScope.launch {
            _boardState.update { it.copy(isSharingCollaborator = true) }
            _homeState.update { it.copy(isSharingCollaborator = true) }
            try {
                if (_boardState.value.slateId == slateId && isDirty) {
                    saveCurrentBoardInternal(showBadge = false)
                }
                val result = syncEngine.shareSlateWithCollaborator(slateId, collaboratorEmail)
                if (result.isSuccess) {
                    onSuccess()
                }
            } finally {
                _boardState.update { it.copy(isSharingCollaborator = false) }
                _homeState.update { it.copy(isSharingCollaborator = false) }
            }
        }
    }

    // --- Theme & Hand Draw Preferences ---

    fun toggleDarkMode() {
        val nextDark = !_homeState.value.darkMode
        _homeState.update { it.copy(darkMode = nextDark) }
        _boardState.update { s ->
            val updatedPen = when {
                nextDark && s.penColor == 0xFF181C24L -> 0xFFF4F7FCL
                !nextDark && s.penColor == 0xFFF4F7FCL -> 0xFF181C24L
                else -> s.penColor
            }
            val updatedText = when {
                nextDark && s.textColor == 0xFF181C24L -> 0xFFF4F7FCL
                !nextDark && s.textColor == 0xFFF4F7FCL -> 0xFF181C24L
                else -> s.textColor
            }
            s.copy(penColor = updatedPen, textColor = updatedText)
        }
        persistPrefs()
    }

    fun toggleHandDraw() {
        val next = !_homeState.value.handDrawEnabled
        _homeState.update { it.copy(handDrawEnabled = next) }
        _boardState.update { it.copy(fingerDraws = next) }
        persistPrefs()
    }

    private fun persistPrefs() {
        val b = _boardState.value
        val h = _homeState.value
        viewModelScope.launch {
            repository.savePreferences(
                SlateRepository.AppPreferences(
                    darkModeOverride = h.darkMode,
                    favourites = b.favourites,
                    activeFavouriteIndex = b.activeFavouriteIndex,
                    handDrawEnabled = h.handDrawEnabled
                )
            )
        }
    }

    // --- Slate Lifecycle & Persistence ---

    fun createAndOpenSlate(onCreated: (String) -> Unit) {
        viewModelScope.launch {
            if (_boardState.value.slateId.isNotEmpty() && isDirty) {
                saveCurrentBoardInternal(showBadge = false)
            }
            val doc = repository.createNewSlate("Untitled Slate")
            syncEngine.onLocalSlateSaved(doc.id)
            refreshSlates()
            onCreated(doc.id)
        }
    }

    fun renameSlateFromHome(slateId: String, newTitle: String) {
        viewModelScope.launch {
            repository.renameSlate(slateId, newTitle)
            syncEngine.onLocalSlateSaved(slateId)
            refreshSlates()
        }
    }

    fun deleteSlateFromHome(slateId: String) {
        viewModelScope.launch {
            repository.deleteSlate(slateId)
            syncEngine.onLocalSlateDeleted(slateId)
            refreshSlates()
        }
    }

    fun openBoard(slateId: String) {
        if (_boardState.value.slateId == slateId) {
            startAutoSaveLoop()
            startCollaborationPollLoop(slateId)
            return
        }
        viewModelScope.launch {
            val doc = repository.loadSlate(slateId) ?: repository.createNewSlate("Untitled Slate")
            undoStack.clear()
            redoStack.clear()
            sessionDeletedItemIds.clear()
            sessionDeletedItemIds.putAll(doc.deletedItemIds)
            openDocVersion = doc.version
            openDocTitleUpdatedAt = doc.titleUpdatedAt
            isDirty = false

            val isDark = _homeState.value.darkMode
            val defaultInk = if (isDark) 0xFFF4F7FCL else 0xFF181C24L

            _boardState.update { prev ->
                prev.copy(
                    slateId = doc.id,
                    title = doc.title,
                    strokes = doc.strokes,
                    texts = doc.texts,
                    images = doc.images,
                    activePopover = ActivePopover.NONE,
                    selectedTextId = null,
                    editingTextId = null,
                    selectedImageId = null,
                    isActivelyDrawing = false,
                    zoomScale = 1f,
                    panOffset = Offset.Zero,
                    canUndo = false,
                    canRedo = false,
                    penColor = if (prev.penColor == 0xFF181C24L || prev.penColor == 0xFFF4F7FCL) defaultInk else prev.penColor,
                    textColor = if (prev.textColor == 0xFF181C24L || prev.textColor == 0xFFF4F7FCL) defaultInk else prev.textColor
                )
            }
            startAutoSaveLoop()
            startCollaborationPollLoop(doc.id)
        }
    }

    private fun startAutoSaveLoop() {
        autoSaveJob?.cancel()
        autoSaveJob = viewModelScope.launch {
            while (true) {
                delay(60_000L) // Autosave every 1 minute while editing -> triggers Drive sync
                if (_boardState.value.slateId.isNotEmpty() && isDirty) {
                    saveCurrentBoardInternal(showBadge = true)
                }
            }
        }
    }

    /**
     * Collaborator live sync: pulls remote Drive updates every 30 seconds while the board is open
     * and merges them via `SlateCrdtMerger` without disrupting active drawing or viewport zoom/pan.
     */
    private fun startCollaborationPollLoop(slateId: String) {
        collabPollJob?.cancel()
        collabPollJob = viewModelScope.launch {
            while (true) {
                delay(30_000L)
                val current = _boardState.value
                if (current.slateId != slateId || !current.driveSync.isSignedIn) continue

                // Wait until finger/stylus lifts so we never disturb an active stroke
                while (_boardState.value.isActivelyDrawing) {
                    delay(250L)
                }

                val snapState = _boardState.value
                if (snapState.slateId != slateId) continue

                val inMemoryDoc = SlateDocument(
                    id = slateId,
                    title = snapState.title.trim().ifEmpty { "Untitled Slate" },
                    updatedAt = System.currentTimeMillis(),
                    strokes = snapState.strokes,
                    texts = snapState.texts.filter { it.text.isNotBlank() || it.id == snapState.editingTextId },
                    images = snapState.images,
                    version = openDocVersion,
                    titleUpdatedAt = openDocTitleUpdatedAt,
                    deletedItemIds = HashMap(sessionDeletedItemIds)
                )

                val merged = syncEngine.pollAndMergeOpenBoard(
                    slateId = slateId,
                    currentInMemoryDoc = inMemoryDoc,
                    hasUnsavedInMemoryEdits = isDirty,
                    isDarkCanvas = _homeState.value.darkMode
                )

                if (merged != null && !_boardState.value.isActivelyDrawing) {
                    openDocVersion = merged.version
                    openDocTitleUpdatedAt = merged.titleUpdatedAt
                    sessionDeletedItemIds.clear()
                    sessionDeletedItemIds.putAll(merged.deletedItemIds)
                    isDirty = false

                    _boardState.update { live ->
                        if (live.slateId != slateId) {
                            live
                        } else {
                            // Keep any empty box currently being typed by user
                            val activeTypingBox = live.editingTextId?.let { editId ->
                                live.texts.find { it.id == editId && merged.texts.none { m -> m.id == editId } }
                            }
                            val combinedTexts = if (activeTypingBox != null) {
                                merged.texts + activeTypingBox
                            } else {
                                merged.texts
                            }
                            live.copy(
                                title = merged.title,
                                strokes = merged.strokes,
                                texts = combinedTexts,
                                images = merged.images
                            )
                        }
                    }
                }
            }
        }
    }

    fun stopBoardSessionAndSave() {
        autoSaveJob?.cancel()
        autoSaveJob = null
        collabPollJob?.cancel()
        collabPollJob = null
        val current = _boardState.value
        if (current.slateId.isEmpty()) return
        viewModelScope.launch {
            saveCurrentBoardInternal(showBadge = true)
            refreshSlates()
        }
    }

    fun triggerImmediateSave(showBadge: Boolean = true) {
        if (_boardState.value.slateId.isEmpty()) return
        viewModelScope.launch {
            saveCurrentBoardInternal(showBadge = showBadge)
            refreshSlates()
        }
    }

    private suspend fun saveCurrentBoardInternal(showBadge: Boolean) {
        val s = _boardState.value
        if (s.slateId.isEmpty()) return
        val cleanedTexts = s.texts.filter { it.text.isNotBlank() || it.id == s.editingTextId }
        val now = System.currentTimeMillis()
        val doc = SlateDocument(
            id = s.slateId,
            title = s.title.trim().ifEmpty { "Untitled Slate" },
            updatedAt = now,
            strokes = s.strokes,
            texts = cleanedTexts,
            images = s.images,
            version = openDocVersion,
            titleUpdatedAt = openDocTitleUpdatedAt,
            deletedItemIds = HashMap(sessionDeletedItemIds)
        )
        val saved = repository.saveSlate(doc, isDarkCanvas = _homeState.value.darkMode)
        openDocVersion = saved.version
        openDocTitleUpdatedAt = saved.titleUpdatedAt
        sessionDeletedItemIds.clear()
        sessionDeletedItemIds.putAll(saved.deletedItemIds)
        isDirty = false

        // Trigger Google Drive sync after autosave / save (queues via WorkManager if offline)
        syncEngine.onLocalSlateSaved(saved.id)

        if (showBadge) {
            triggerSavedIndicator()
        }
    }

    private fun triggerSavedIndicator() {
        savedBadgeJob?.cancel()
        _boardState.update { it.copy(showSavedBadge = true) }
        savedBadgeJob = viewModelScope.launch {
            delay(1800L)
            _boardState.update { it.copy(showSavedBadge = false) }
        }
    }

    fun showToast(msg: String) {
        toastJob?.cancel()
        _boardState.update { it.copy(toastMessage = msg) }
        toastJob = viewModelScope.launch {
            delay(2500L)
            _boardState.update { it.copy(toastMessage = null) }
        }
    }

    fun showHomeToast(msg: String) {
        homeToastJob?.cancel()
        _homeState.update { it.copy(toastMessage = msg) }
        homeToastJob = viewModelScope.launch {
            delay(2600L)
            _homeState.update { it.copy(toastMessage = null) }
        }
    }

    fun updateBoardTitle(newTitle: String) {
        openDocTitleUpdatedAt = System.currentTimeMillis()
        _boardState.update { it.copy(title = newTitle) }
        isDirty = true
    }

    fun commitTitleEdit() {
        val current = _boardState.value
        val clean = current.title.trim().ifEmpty { "Untitled Slate" }
        openDocTitleUpdatedAt = System.currentTimeMillis()
        _boardState.update { it.copy(title = clean) }
        triggerImmediateSave(showBadge = true)
    }

    // --- Tool & Popover Management ---

    fun onToolTapped(tool: ToolType) {
        _boardState.update { s ->
            if (s.activeTool == tool) {
                val targetPopover = when (tool) {
                    ToolType.PEN -> ActivePopover.PEN
                    ToolType.ERASER -> ActivePopover.ERASER
                    ToolType.HIGHLIGHTER -> ActivePopover.HIGHLIGHTER
                    ToolType.TEXT -> ActivePopover.TEXT
                }
                s.copy(
                    activePopover = if (s.activePopover == targetPopover) ActivePopover.NONE else targetPopover
                )
            } else {
                s.copy(
                    activeTool = tool,
                    activePopover = ActivePopover.NONE,
                    selectedImageId = null,
                    editingTextId = if (tool != ToolType.TEXT) null else s.editingTextId,
                    selectedTextId = if (tool != ToolType.TEXT) null else s.selectedTextId
                )
            }
        }
    }

    fun togglePopover(popover: ActivePopover) {
        _boardState.update { s ->
            s.copy(activePopover = if (s.activePopover == popover) ActivePopover.NONE else popover)
        }
    }

    fun dismissPopoversAndSelections() {
        _boardState.update { s ->
            val filteredTexts = s.texts.filter { it.text.isNotBlank() }
            s.copy(
                texts = filteredTexts,
                activePopover = ActivePopover.NONE,
                selectedImageId = null,
                selectedTextId = null,
                editingTextId = null
            )
        }
    }

    fun updatePenSettings(color: Long? = null, size: Float? = null, opacity: Float? = null) {
        _boardState.update { s ->
            s.copy(
                penColor = color ?: s.penColor,
                penSize = (size ?: s.penSize).coerceIn(1.5f, 42f),
                penOpacity = (opacity ?: s.penOpacity).coerceIn(0.1f, 1f),
                activeFavouriteIndex = -1
            )
        }
    }

    fun updateHighlighterSettings(color: Long? = null, size: Float? = null, opacity: Float? = null) {
        _boardState.update { s ->
            s.copy(
                highlighterColor = color ?: s.highlighterColor,
                highlighterSize = (size ?: s.highlighterSize).coerceIn(8f, 64f),
                highlighterOpacity = (opacity ?: s.highlighterOpacity).coerceIn(0.1f, 0.85f),
                activeFavouriteIndex = -1
            )
        }
    }

    fun updateEraserSettings(size: Float? = null, mode: EraserMode? = null) {
        _boardState.update { s ->
            s.copy(
                eraserSize = (size ?: s.eraserSize).coerceIn(6f, 80f),
                eraserMode = mode ?: s.eraserMode
            )
        }
    }

    fun setFingerDraws(enabled: Boolean) {
        _homeState.update { it.copy(handDrawEnabled = enabled) }
        _boardState.update { it.copy(fingerDraws = enabled) }
        persistPrefs()
    }

    fun updateTextSettings(color: Long? = null, fontSize: Float? = null) {
        val now = System.currentTimeMillis()
        _boardState.update { s ->
            val nextColor = color ?: s.textColor
            val nextSize = (fontSize ?: s.textSize).coerceIn(14f, 64f)
            val targetId = s.selectedTextId ?: s.editingTextId
            val updatedTexts = if (targetId != null) {
                isDirty = true
                s.texts.map { t ->
                    if (t.id == targetId) {
                        t.copy(colorArgb = nextColor, fontSize = nextSize, updatedAt = now)
                    } else t
                }
            } else {
                s.texts
            }
            s.copy(
                textColor = nextColor,
                textSize = nextSize,
                texts = updatedTexts
            )
        }
    }

    // --- Favourites Capsule (3 Slots) ---

    fun selectFavouriteSlot(index: Int) {
        val s = _boardState.value
        val preset = s.favourites.getOrNull(index) ?: return
        _boardState.update { state ->
            when (preset.tool) {
                ToolType.HIGHLIGHTER -> state.copy(
                    activeTool = ToolType.HIGHLIGHTER,
                    highlighterColor = preset.colorArgb,
                    highlighterSize = preset.size,
                    highlighterOpacity = preset.opacity,
                    activeFavouriteIndex = index,
                    activePopover = ActivePopover.NONE
                )
                else -> state.copy(
                    activeTool = ToolType.PEN,
                    penColor = preset.colorArgb,
                    penSize = preset.size,
                    penOpacity = preset.opacity,
                    activeFavouriteIndex = index,
                    activePopover = ActivePopover.NONE
                )
            }
        }
        persistPrefs()
    }

    fun saveCurrentToFavouriteSlot(index: Int, savedMessage: String) {
        if (index !in 0..2) return
        val s = _boardState.value
        val preset = when (s.activeTool) {
            ToolType.HIGHLIGHTER -> ToolPreset(
                tool = ToolType.HIGHLIGHTER,
                colorArgb = s.highlighterColor,
                size = s.highlighterSize,
                opacity = s.highlighterOpacity
            )
            else -> ToolPreset(
                tool = ToolType.PEN,
                colorArgb = s.penColor,
                size = s.penSize,
                opacity = s.penOpacity
            )
        }
        val updated = s.favourites.toMutableList().apply {
            if (size == 3) this[index] = preset
        }
        _boardState.update {
            it.copy(
                favourites = updated,
                activeFavouriteIndex = index,
                activeTool = preset.tool
            )
        }
        persistPrefs()
        showToast(savedMessage)
    }

    // --- Undo / Redo ---

    private fun pushUndoSnapshot() {
        val s = _boardState.value
        if (undoStack.size >= 50) {
            undoStack.removeFirst()
        }
        undoStack.addLast(BoardSnapshot(s.strokes, s.texts, s.images))
        redoStack.clear()
        updateHistoryFlags()
    }

    private fun updateHistoryFlags() {
        _boardState.update {
            it.copy(
                canUndo = undoStack.isNotEmpty(),
                canRedo = redoStack.isNotEmpty()
            )
        }
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        val current = _boardState.value
        val now = System.currentTimeMillis()
        redoStack.addLast(BoardSnapshot(current.strokes, current.texts, current.images))
        val prev = undoStack.removeLast()

        // Track tombstones for items removed by undo and refresh timestamps for restored items
        val prevStrokeIds = prev.strokes.asSequence().map { it.id }.toHashSet()
        val prevTextIds = prev.texts.asSequence().map { it.id }.toHashSet()
        val prevImgIds = prev.images.asSequence().map { it.id }.toHashSet()
        current.strokes.forEach { if (it.id !in prevStrokeIds) sessionDeletedItemIds[it.id] = now }
        current.texts.forEach { if (it.id !in prevTextIds) sessionDeletedItemIds[it.id] = now }
        current.images.forEach { if (it.id !in prevImgIds) sessionDeletedItemIds[it.id] = now }

        val restoredStrokes = prev.strokes.map { s ->
            if (sessionDeletedItemIds.remove(s.id) != null) s.copy(updatedAt = now) else s
        }
        val restoredTexts = prev.texts.map { t ->
            if (sessionDeletedItemIds.remove(t.id) != null) t.copy(updatedAt = now) else t
        }
        val restoredImages = prev.images.map { img ->
            if (sessionDeletedItemIds.remove(img.id) != null) img.copy(updatedAt = now) else img
        }

        isDirty = true
        _boardState.update {
            it.copy(
                strokes = restoredStrokes,
                texts = restoredTexts,
                images = restoredImages,
                canUndo = undoStack.isNotEmpty(),
                canRedo = redoStack.isNotEmpty(),
                selectedImageId = null,
                editingTextId = null
            )
        }
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        val current = _boardState.value
        val now = System.currentTimeMillis()
        undoStack.addLast(BoardSnapshot(current.strokes, current.texts, current.images))
        val next = redoStack.removeLast()

        val nextStrokeIds = next.strokes.asSequence().map { it.id }.toHashSet()
        val nextTextIds = next.texts.asSequence().map { it.id }.toHashSet()
        val nextImgIds = next.images.asSequence().map { it.id }.toHashSet()
        current.strokes.forEach { if (it.id !in nextStrokeIds) sessionDeletedItemIds[it.id] = now }
        current.texts.forEach { if (it.id !in nextTextIds) sessionDeletedItemIds[it.id] = now }
        current.images.forEach { if (it.id !in nextImgIds) sessionDeletedItemIds[it.id] = now }

        val restoredStrokes = next.strokes.map { s ->
            if (sessionDeletedItemIds.remove(s.id) != null) s.copy(updatedAt = now) else s
        }
        val restoredTexts = next.texts.map { t ->
            if (sessionDeletedItemIds.remove(t.id) != null) t.copy(updatedAt = now) else t
        }
        val restoredImages = next.images.map { img ->
            if (sessionDeletedItemIds.remove(img.id) != null) img.copy(updatedAt = now) else img
        }

        isDirty = true
        _boardState.update {
            it.copy(
                strokes = restoredStrokes,
                texts = restoredTexts,
                images = restoredImages,
                canUndo = undoStack.isNotEmpty(),
                canRedo = redoStack.isNotEmpty(),
                selectedImageId = null,
                editingTextId = null
            )
        }
    }

    // --- Drawing & Canvas Gestures ---

    fun setActivelyDrawing(drawing: Boolean) {
        if (!drawing) {
            lineEraseSnapshotCaptured = false
        }
        _boardState.update { s ->
            if (s.isActivelyDrawing == drawing && (!drawing || s.activePopover == ActivePopover.NONE)) {
                s
            } else {
                s.copy(
                    isActivelyDrawing = drawing,
                    activePopover = if (drawing) ActivePopover.NONE else s.activePopover
                )
            }
        }
    }

    fun updateViewport(scale: Float, offset: Offset) {
        _boardState.update {
            it.copy(
                zoomScale = scale.coerceIn(0.20f, 6.0f),
                panOffset = offset
            )
        }
    }

    fun commitStroke(points: List<StrokePoint>) {
        if (points.isEmpty()) return
        val s = _boardState.value
        val now = System.currentTimeMillis()
        val stroke = when (s.activeTool) {
            ToolType.PEN -> StrokeItem(
                id = UUID.randomUUID().toString(),
                tool = ToolType.PEN,
                colorArgb = s.penColor,
                size = s.penSize,
                opacity = s.penOpacity,
                points = points,
                updatedAt = now
            )
            ToolType.HIGHLIGHTER -> StrokeItem(
                id = UUID.randomUUID().toString(),
                tool = ToolType.HIGHLIGHTER,
                colorArgb = s.highlighterColor,
                size = s.highlighterSize,
                opacity = s.highlighterOpacity,
                points = points,
                updatedAt = now
            )
            ToolType.ERASER -> {
                if (s.eraserMode == EraserMode.AREA) {
                    if (s.strokes.isEmpty()) return
                    StrokeItem(
                        id = UUID.randomUUID().toString(),
                        tool = ToolType.ERASER,
                        colorArgb = 0x00000000L,
                        size = s.eraserSize,
                        opacity = 1f,
                        points = points,
                        updatedAt = now
                    )
                } else {
                    return
                }
            }
            ToolType.TEXT -> return
        }

        pushUndoSnapshot()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                strokes = state.strokes + stroke,
                canUndo = undoStack.isNotEmpty(),
                canRedo = false
            )
        }
    }

    /**
     * Erases whole strokes touched by the brush when Eraser is in LINE mode and records CRDT tombstones.
     */
    fun eraseLineAt(worldX: Float, worldY: Float) {
        val s = _boardState.value
        if (s.strokes.isEmpty()) return
        val radius = s.eraserSize * 0.5f
        val hitStrokes = s.strokes.filter { stroke ->
            StrokeRenderer.hitTestStroke(stroke, worldX, worldY, radius)
        }
        if (hitStrokes.isEmpty()) return

        if (!lineEraseSnapshotCaptured) {
            pushUndoSnapshot()
            lineEraseSnapshotCaptured = true
        }
        val now = System.currentTimeMillis()
        val hitIds = hitStrokes.map { it.id }.toHashSet()
        for (id in hitIds) {
            sessionDeletedItemIds[id] = now
        }
        isDirty = true
        _boardState.update { state ->
            state.copy(
                strokes = state.strokes.filterNot { it.id in hitIds },
                canUndo = undoStack.isNotEmpty(),
                canRedo = false
            )
        }
    }

    // --- Text Boxes ---

    fun addOrSelectTextBoxAt(worldX: Float, worldY: Float) {
        val s = _boardState.value
        val hitExisting = s.texts.lastOrNull {
            it.approximateBounds().inflate(12f).contains(Offset(worldX, worldY))
        }
        if (hitExisting != null) {
            _boardState.update {
                it.copy(
                    selectedTextId = hitExisting.id,
                    editingTextId = hitExisting.id,
                    selectedImageId = null,
                    textColor = hitExisting.colorArgb,
                    textSize = hitExisting.fontSize,
                    activePopover = ActivePopover.NONE
                )
            }
            return
        }

        pushUndoSnapshot()
        isDirty = true
        val now = System.currentTimeMillis()
        val newBox = TextBoxItem(
            id = UUID.randomUUID().toString(),
            text = "",
            x = worldX,
            y = worldY - s.textSize * 0.6f,
            fontSize = s.textSize,
            scale = 1f,
            colorArgb = s.textColor,
            updatedAt = now
        )
        _boardState.update { state ->
            state.copy(
                texts = state.texts.filter { it.text.isNotBlank() } + newBox,
                selectedTextId = newBox.id,
                editingTextId = newBox.id,
                selectedImageId = null,
                activePopover = ActivePopover.NONE
            )
        }
    }

    fun selectTextBox(id: String, startEditing: Boolean) {
        _boardState.update { state ->
            val target = state.texts.find { it.id == id }
            state.copy(
                selectedTextId = id,
                editingTextId = if (startEditing) id else state.editingTextId,
                selectedImageId = null,
                textColor = target?.colorArgb ?: state.textColor,
                textSize = target?.fontSize ?: state.textSize
            )
        }
    }

    fun updateTextContent(id: String, newText: String) {
        val now = System.currentTimeMillis()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                texts = state.texts.map {
                    if (it.id == id) it.copy(text = newText, updatedAt = now) else it
                }
            )
        }
    }

    fun transformTextBox(id: String, panDeltaWorld: Offset, scaleChange: Float) {
        val now = System.currentTimeMillis()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                texts = state.texts.map { t ->
                    if (t.id == id) {
                        t.copy(
                            x = t.x + panDeltaWorld.x,
                            y = t.y + panDeltaWorld.y,
                            scale = (t.scale * scaleChange).coerceIn(0.4f, 5.0f),
                            updatedAt = now
                        )
                    } else t
                }
            )
        }
    }

    fun deleteTextBox(id: String) {
        pushUndoSnapshot()
        sessionDeletedItemIds[id] = System.currentTimeMillis()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                texts = state.texts.filterNot { it.id == id },
                selectedTextId = if (state.selectedTextId == id) null else state.selectedTextId,
                editingTextId = if (state.editingTextId == id) null else state.editingTextId
            )
        }
    }

    // --- Placed Images ---

    fun importImageUri(uri: Uri, viewportCenterWorld: Offset) {
        viewModelScope.launch {
            val imported = repository.importImageFromUri(uri) ?: return@launch
            placeImportedImage(imported.first, imported.second.first, imported.second.second, viewportCenterWorld)
        }
    }

    fun importClipboardBitmap(bitmap: Bitmap, viewportCenterWorld: Offset) {
        viewModelScope.launch {
            val imported = repository.importBitmapDirectly(bitmap) ?: return@launch
            placeImportedImage(imported.first, imported.second.first, imported.second.second, viewportCenterWorld)
        }
    }

    private fun placeImportedImage(fileName: String, rawW: Int, rawH: Int, centerWorld: Offset) {
        pushUndoSnapshot()
        isDirty = true
        val targetMaxWorld = 340f / _boardState.value.zoomScale.coerceAtLeast(0.4f)
        val ratio = min(targetMaxWorld / max(1, rawW), targetMaxWorld / max(1, rawH))
        val w = max(80f, rawW * ratio)
        val h = max(80f, rawH * ratio)
        val now = System.currentTimeMillis()

        val item = PlacedImageItem(
            id = UUID.randomUUID().toString(),
            fileName = fileName,
            x = centerWorld.x - w / 2f,
            y = centerWorld.y - h / 2f,
            width = w,
            height = h,
            scale = 1f,
            rotation = 0f,
            updatedAt = now
        )
        _boardState.update { state ->
            state.copy(
                images = state.images + item,
                selectedImageId = item.id,
                selectedTextId = null,
                editingTextId = null,
                activePopover = ActivePopover.NONE
            )
        }
    }

    fun selectPlacedImage(id: String?) {
        _boardState.update {
            it.copy(
                selectedImageId = id,
                selectedTextId = if (id != null) null else it.selectedTextId,
                editingTextId = if (id != null) null else it.editingTextId,
                activePopover = ActivePopover.NONE
            )
        }
    }

    fun beginObjectTransformSnapshot() {
        pushUndoSnapshot()
    }

    fun transformPlacedImage(
        id: String,
        panDeltaWorld: Offset,
        scaleFactor: Float = 1f,
        rotationDeltaDeg: Float = 0f
    ) {
        val now = System.currentTimeMillis()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                images = state.images.map { img ->
                    if (img.id == id) {
                        img.copy(
                            x = img.x + panDeltaWorld.x,
                            y = img.y + panDeltaWorld.y,
                            scale = (img.scale * scaleFactor).coerceIn(0.2f, 6.0f),
                            rotation = (img.rotation + rotationDeltaDeg) % 360f,
                            updatedAt = now
                        )
                    } else img
                }
            )
        }
    }

    fun deletePlacedImage(id: String) {
        pushUndoSnapshot()
        sessionDeletedItemIds[id] = System.currentTimeMillis()
        isDirty = true
        _boardState.update { state ->
            state.copy(
                images = state.images.filterNot { it.id == id },
                selectedImageId = if (state.selectedImageId == id) null else state.selectedImageId
            )
        }
    }

    // --- Export & Share ---

    fun exportBoardForShare(
        solidBackground: Boolean,
        solidBgColorArgb: Int,
        onReady: (Uri) -> Unit
    ) {
        val s = _boardState.value
        if (s.isExporting) return
        _boardState.update { it.copy(isExporting = true, activePopover = ActivePopover.NONE) }
        viewModelScope.launch {
            saveCurrentBoardInternal(showBadge = false)
            val doc = SlateDocument(
                id = s.slateId,
                title = s.title,
                updatedAt = System.currentTimeMillis(),
                strokes = s.strokes,
                texts = s.texts.filter { it.text.isNotBlank() },
                images = s.images
            )
            val uri = repository.exportBoardToShareUri(
                document = doc,
                solidBackground = solidBackground,
                isDarkCanvas = _homeState.value.darkMode,
                solidBackgroundArgb = solidBgColorArgb
            )
            _boardState.update { it.copy(isExporting = false) }
            if (uri != null) {
                onReady(uri)
            }
        }
    }
}
