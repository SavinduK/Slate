package com.savindu.slate.viewmodel

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.BoardSnapshot
import com.savindu.slate.model.DefaultFavourites
import com.savindu.slate.model.DriveSyncUiState
import com.savindu.slate.model.EraserMode
import com.savindu.slate.model.PlacedImageItem
import com.savindu.slate.model.SelectionMode
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.SlateSummary
import com.savindu.slate.model.StrokeItem
import com.savindu.slate.model.StrokePoint
import com.savindu.slate.model.TextBoxItem
import com.savindu.slate.model.TextWorldLayout
import com.savindu.slate.model.ToolPreset
import com.savindu.slate.model.ToolType
import com.savindu.slate.sync.DriveSyncEngine
import com.savindu.slate.ui.canvas.CanvasSelectionHelper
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

    // Customizable Favourites toolbar
    val favourites: List<ToolPreset> = DefaultFavourites,
    val activeFavouriteIndex: Int = 0,
    val isCustomizingFavourites: Boolean = false,

    // Selection & live state
    val selectionMode: SelectionMode = SelectionMode.FREEFORM,
    val selectedTextId: String? = null,
    val editingTextId: String? = null,
    val selectedImageId: String? = null,
    val selectedStrokeIds: Set<String> = emptySet(),
    val selectedTextIds: Set<String> = emptySet(),
    val selectedImageIds: Set<String> = emptySet(),
    val selectionBoundsWorld: Rect? = null,
    val isActivelyDrawing: Boolean = false,
    val fingerDraws: Boolean = false,

    // Viewport pan & zoom
    val zoomScale: Float = 1f,
    val panOffset: Offset = Offset.Zero,

    // History flags
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,

    // Drive Sync state
    val driveSync: DriveSyncUiState = DriveSyncUiState(),

    // Feedback indicators
    val showSavedBadge: Boolean = false,
    val toastMessage: String? = null,
    val isExporting: Boolean = false
) {
    val hasLassoSelection: Boolean
        get() = selectedStrokeIds.isNotEmpty() ||
            selectedTextIds.isNotEmpty() ||
            selectedImageIds.isNotEmpty()

    fun currentBrushPreset(): ToolPreset? {
        return when (activeTool) {
            ToolType.PEN -> ToolPreset(ToolType.PEN, penColor, penSize, penOpacity)
            ToolType.HIGHLIGHTER -> ToolPreset(
                ToolType.HIGHLIGHTER,
                highlighterColor,
                highlighterSize,
                highlighterOpacity
            )
            else -> null
        }
    }

    fun matchingFavouriteIndex(preset: ToolPreset? = currentBrushPreset()): Int {
        if (preset == null) return -1
        return favourites.indexOfFirst { it.matches(preset) }
    }
}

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
    private val textWorldLayouts = HashMap<String, TextWorldLayout>()
    private var openDocVersion: Long = 1L
    private var openDocTitleUpdatedAt: Long = 0L

    private var lineEraseSnapshotCaptured = false
    private var isDirty = false
    private var autoSaveJob: Job? = null
    private var debouncedSaveJob: Job? = null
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

    // --- Google Drive Sign-In & Manual Sync (drive.file) ---

    fun startDriveSignIn(
        activity: Activity,
        onLaunchConsent: (PendingIntent) -> Unit,
        onLaunchActivityConsent: (Intent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.startSignInOrScopeAuth(activity)
            dispatchAuthOutcome(outcome, onLaunchConsent, onLaunchActivityConsent)
        }
    }

    fun handleDriveConsentResult(
        resultCode: Int,
        data: Intent?,
        onLaunchConsent: (PendingIntent) -> Unit,
        onLaunchActivityConsent: (Intent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.completeConsentIntent(resultCode, data)
            dispatchAuthOutcome(outcome, onLaunchConsent, onLaunchActivityConsent)
        }
    }

    fun handleDriveFallbackActivityResult(
        resultCode: Int,
        data: Intent?,
        onLaunchConsent: (PendingIntent) -> Unit,
        onLaunchActivityConsent: (Intent) -> Unit
    ) {
        viewModelScope.launch {
            val outcome = syncEngine.completeFallbackActivityIntent(resultCode, data)
            dispatchAuthOutcome(outcome, onLaunchConsent, onLaunchActivityConsent)
        }
    }

    private fun dispatchAuthOutcome(
        outcome: DriveSyncEngine.InteractiveAuthOutcome,
        onLaunchConsent: (PendingIntent) -> Unit,
        onLaunchActivityConsent: (Intent) -> Unit
    ) {
        when (outcome) {
            is DriveSyncEngine.InteractiveAuthOutcome.LaunchConsentSheet -> {
                onLaunchConsent(outcome.pendingIntent)
            }

            is DriveSyncEngine.InteractiveAuthOutcome.LaunchActivityConsent -> {
                onLaunchActivityConsent(outcome.intent)
            }

            else -> Unit
        }
    }

    fun triggerManualDriveSync(
        activity: Activity?,
        onLaunchConsent: (PendingIntent) -> Unit,
        onLaunchActivityConsent: (Intent) -> Unit
    ) {
        val drive = _homeState.value.driveSync
        if (!drive.isSignedIn) {
            if (activity != null) {
                startDriveSignIn(activity, onLaunchConsent, onLaunchActivityConsent)
            }
            return
        }
        viewModelScope.launch {
            // Check if silent token still valid; if re-consent is required and activity present, prompt cleanly
            val token = syncEngine.authManager.getValidAccessToken(
                signedInEmail = drive.signedInEmail
            )
            val pendingResolution = syncEngine.authManager.pendingResolutionIntent
            val pendingFallbackIntent = syncEngine.authManager.pendingFallbackActivityIntent
            if (token == null && pendingResolution != null) {
                onLaunchConsent(pendingResolution)
            } else if (token == null && pendingFallbackIntent != null) {
                onLaunchActivityConsent(pendingFallbackIntent)
            } else if (token == null && activity != null && syncEngine.isNetworkConnected()) {
                startDriveSignIn(activity, onLaunchConsent, onLaunchActivityConsent)
            } else {
                syncEngine.requestBackgroundSync(
                    emitToastOnError = true,
                    bypassConnectivityPrecheck = true
                )
            }
        }
    }

    fun signOutDrive() {
        viewModelScope.launch {
            syncEngine.signOut()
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
            debouncedSaveJob?.cancel()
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
            return
        }
        viewModelScope.launch {
            debouncedSaveJob?.cancel()
            val existedBefore = repository.getSlateBinaryFile(slateId).exists()
            val doc = repository.loadSlate(slateId) ?: repository.createNewSlate("Untitled Slate")
            if (!existedBefore) {
                syncEngine.onLocalSlateSaved(doc.id)
            }
            undoStack.clear()
            redoStack.clear()
            sessionDeletedItemIds.clear()
            sessionDeletedItemIds.putAll(doc.deletedItemIds)
            textWorldLayouts.clear()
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
                    selectedStrokeIds = emptySet(),
                    selectedTextIds = emptySet(),
                    selectedImageIds = emptySet(),
                    selectionBoundsWorld = null,
                    isCustomizingFavourites = false,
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
        }
    }

    private fun startAutoSaveLoop() {
        autoSaveJob?.cancel()
        autoSaveJob = viewModelScope.launch {
            while (true) {
                delay(60_000L) // Safety periodic autosave fallback while editing
                if (_boardState.value.slateId.isNotEmpty() && isDirty) {
                    saveCurrentBoardInternal(showBadge = true)
                }
            }
        }
    }

    /**
     * Debounced autosave (2.5s after last board edit) so strokes, notes, and images drawn on newly
     * created or open slates are persisted to disk and synced to Google Drive promptly without
     * blocking active drawing.
     */
    private fun scheduleDebouncedSave() {
        debouncedSaveJob?.cancel()
        debouncedSaveJob = viewModelScope.launch {
            delay(2_500L)
            while (_boardState.value.isActivelyDrawing) {
                delay(300L)
            }
            if (_boardState.value.slateId.isNotEmpty() && isDirty) {
                saveCurrentBoardInternal(showBadge = false)
                refreshSlates()
            }
        }
    }

    fun stopBoardSessionAndSave() {
        autoSaveJob?.cancel()
        autoSaveJob = null
        debouncedSaveJob?.cancel()
        debouncedSaveJob = null
        val current = _boardState.value
        if (current.slateId.isEmpty()) return
        viewModelScope.launch {
            if (isDirty) {
                saveCurrentBoardInternal(showBadge = true)
            } else {
                // Ensure newly created untouched slates also sync if not yet uploaded
                syncEngine.onLocalSlateSaved(current.slateId)
            }
            refreshSlates()
        }
    }

    fun triggerImmediateSave(showBadge: Boolean = true) {
        if (_boardState.value.slateId.isEmpty()) return
        debouncedSaveJob?.cancel()
        debouncedSaveJob = null
        viewModelScope.launch {
            if (isDirty) {
                saveCurrentBoardInternal(showBadge = showBadge)
            }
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
        scheduleDebouncedSave()
    }

    fun commitTitleEdit() {
        val current = _boardState.value
        val clean = current.title.trim().ifEmpty { "Untitled Slate" }
        openDocTitleUpdatedAt = System.currentTimeMillis()
        _boardState.update { it.copy(title = clean) }
        isDirty = true
        triggerImmediateSave(showBadge = true)
    }

    // --- Tool & Popover Management ---

    fun onToolTapped(tool: ToolType) {
        _boardState.update { s ->
            if (s.activeTool == tool) {
                if (tool == ToolType.SELECT) {
                    val toggledMode = if (s.selectionMode == SelectionMode.FREEFORM) {
                        SelectionMode.RECTANGLE
                    } else {
                        SelectionMode.FREEFORM
                    }
                    s.copy(
                        selectionMode = toggledMode,
                        activePopover = ActivePopover.NONE
                    )
                } else {
                    val targetPopover = when (tool) {
                        ToolType.PEN -> ActivePopover.PEN
                        ToolType.ERASER -> ActivePopover.ERASER
                        ToolType.HIGHLIGHTER -> ActivePopover.HIGHLIGHTER
                        ToolType.TEXT -> ActivePopover.TEXT
                        ToolType.SELECT -> ActivePopover.NONE
                    }
                    s.copy(
                        activePopover = if (targetPopover == ActivePopover.NONE || s.activePopover == targetPopover) {
                            ActivePopover.NONE
                        } else {
                            targetPopover
                        }
                    )
                }
            } else {
                s.copy(
                    activeTool = tool,
                    activePopover = ActivePopover.NONE,
                    isCustomizingFavourites = false,
                    selectedImageId = null,
                    selectedStrokeIds = if (tool != ToolType.SELECT) emptySet() else s.selectedStrokeIds,
                    selectedTextIds = if (tool != ToolType.SELECT) emptySet() else s.selectedTextIds,
                    selectedImageIds = if (tool != ToolType.SELECT) emptySet() else s.selectedImageIds,
                    selectionBoundsWorld = if (tool != ToolType.SELECT) null else s.selectionBoundsWorld,
                    editingTextId = if (tool != ToolType.TEXT) null else s.editingTextId,
                    selectedTextId = if (tool != ToolType.TEXT) null else s.selectedTextId
                )
            }
        }
    }

    fun setSelectionMode(mode: SelectionMode) {
        _boardState.update { s ->
            s.copy(
                selectionMode = mode,
                activePopover = ActivePopover.NONE
            )
        }
    }

    fun updateTextWorldLayout(textId: String, layout: TextWorldLayout) {
        textWorldLayouts[textId] = layout
    }

    fun togglePopover(popover: ActivePopover) {
        _boardState.update { s ->
            s.copy(
                activePopover = if (s.activePopover == popover) ActivePopover.NONE else popover,
                isCustomizingFavourites = false
            )
        }
    }

    fun dismissPopoversAndSelections() {
        _boardState.update { s ->
            val filteredTexts = s.texts.filter { it.text.isNotBlank() }
            s.copy(
                texts = filteredTexts,
                activePopover = ActivePopover.NONE,
                isCustomizingFavourites = false,
                selectedImageId = null,
                selectedTextId = null,
                editingTextId = null,
                selectedStrokeIds = emptySet(),
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                selectionBoundsWorld = null
            )
        }
    }

    fun clearLassoSelection() {
        _boardState.update { s ->
            s.copy(
                selectedStrokeIds = emptySet(),
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                selectionBoundsWorld = null
            )
        }
    }

    fun updatePenSettings(color: Long? = null, size: Float? = null, opacity: Float? = null) {
        _boardState.update { s ->
            val nextColor = color ?: s.penColor
            val nextSize = (size ?: s.penSize).coerceIn(1.5f, 42f)
            val nextOpacity = (opacity ?: s.penOpacity).coerceIn(0.1f, 1f)
            val candidate = ToolPreset(ToolType.PEN, nextColor, nextSize, nextOpacity)
            val matchedIdx = s.favourites.indexOfFirst { it.matches(candidate) }
            s.copy(
                penColor = nextColor,
                penSize = nextSize,
                penOpacity = nextOpacity,
                activeFavouriteIndex = matchedIdx
            )
        }
    }

    fun updateHighlighterSettings(color: Long? = null, size: Float? = null, opacity: Float? = null) {
        _boardState.update { s ->
            val nextColor = color ?: s.highlighterColor
            val nextSize = (size ?: s.highlighterSize).coerceIn(8f, 64f)
            val nextOpacity = (opacity ?: s.highlighterOpacity).coerceIn(0.1f, 0.85f)
            val candidate = ToolPreset(ToolType.HIGHLIGHTER, nextColor, nextSize, nextOpacity)
            val matchedIdx = s.favourites.indexOfFirst { it.matches(candidate) }
            s.copy(
                highlighterColor = nextColor,
                highlighterSize = nextSize,
                highlighterOpacity = nextOpacity,
                activeFavouriteIndex = matchedIdx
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
        if (isDirty) {
            scheduleDebouncedSave()
        }
    }

    // --- Customizable Favourites Capsule ---

    companion object {
        const val MAX_FAVOURITES = 8
    }

    fun toggleCustomizeFavourites() {
        _boardState.update { s ->
            s.copy(isCustomizingFavourites = !s.isCustomizingFavourites)
        }
    }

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
                    activePopover = ActivePopover.NONE,
                    selectedStrokeIds = emptySet(),
                    selectedTextIds = emptySet(),
                    selectedImageIds = emptySet(),
                    selectionBoundsWorld = null
                )
                else -> state.copy(
                    activeTool = ToolType.PEN,
                    penColor = preset.colorArgb,
                    penSize = preset.size,
                    penOpacity = preset.opacity,
                    activeFavouriteIndex = index,
                    activePopover = ActivePopover.NONE,
                    selectedStrokeIds = emptySet(),
                    selectedTextIds = emptySet(),
                    selectedImageIds = emptySet(),
                    selectionBoundsWorld = null
                )
            }
        }
        persistPrefs()
    }

    /**
     * Adds the currently configured Pen (or Highlighter) preset to Favourites, or removes it if
     * already present when toggled from the Add/Remove button.
     */
    fun addCurrentPenToFavourites(
        addedMessage: String,
        removedMessage: String,
        limitMessage: String
    ) {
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

        val existingIdx = s.favourites.indexOfFirst { it.matches(preset) }
        if (existingIdx >= 0) {
            removeFavouriteSlot(existingIdx, removedMessage)
            return
        }
        if (s.favourites.size >= MAX_FAVOURITES) {
            showToast(limitMessage)
            return
        }

        val updated = s.favourites + preset
        val newIndex = updated.lastIndex
        _boardState.update {
            it.copy(
                favourites = updated,
                activeFavouriteIndex = newIndex,
                activeTool = preset.tool
            )
        }
        persistPrefs()
        showToast(addedMessage)
    }

    fun removeFavouriteSlot(index: Int, removedMessage: String? = null) {
        val s = _boardState.value
        if (index !in s.favourites.indices) return
        val updated = s.favourites.toMutableList().apply { removeAt(index) }
        val nextActive = when {
            updated.isEmpty() -> -1
            s.activeFavouriteIndex == index -> -1
            s.activeFavouriteIndex > index -> s.activeFavouriteIndex - 1
            else -> s.activeFavouriteIndex.coerceAtMost(updated.lastIndex)
        }
        _boardState.update {
            it.copy(
                favourites = updated,
                activeFavouriteIndex = nextActive,
                isCustomizingFavourites = if (updated.isEmpty()) false else it.isCustomizingFavourites
            )
        }
        persistPrefs()
        if (removedMessage != null) {
            showToast(removedMessage)
        }
    }

    fun saveCurrentToFavouriteSlot(index: Int, savedMessage: String) {
        val s = _boardState.value
        if (index !in s.favourites.indices) return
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
            this[index] = preset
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
                editingTextId = null,
                selectedStrokeIds = emptySet(),
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                selectionBoundsWorld = null
            )
        }
        scheduleDebouncedSave()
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
                editingTextId = null,
                selectedStrokeIds = emptySet(),
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                selectionBoundsWorld = null
            )
        }
        scheduleDebouncedSave()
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
            ToolType.TEXT, ToolType.SELECT -> return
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
    }

    // --- Select Tool (Rectangle & Freeform Lasso Selection of Text Parts, Ink Strokes & Objects) ---

    fun selectAtPoint(worldX: Float, worldY: Float) {
        val s = _boardState.value
        val pt = Offset(worldX, worldY)
        val layoutsSnapshot = HashMap(textWorldLayouts)

        // Check typed text boxes first (topmost first) using exact measured bounds when available
        val hitText = s.texts.lastOrNull {
            it.text.isNotBlank() &&
                CanvasSelectionHelper.resolveTextBoxBounds(it, layoutsSnapshot).inflate(10f).contains(pt)
        }
        if (hitText != null) {
            val bounds = CanvasSelectionHelper.computeSelectionBounds(
                strokes = s.strokes,
                selectedStrokeIds = emptySet(),
                texts = s.texts,
                selectedTextIds = setOf(hitText.id),
                images = s.images,
                selectedImageIds = emptySet(),
                textLayouts = layoutsSnapshot
            )
            _boardState.update {
                it.copy(
                    selectedStrokeIds = emptySet(),
                    selectedTextIds = setOf(hitText.id),
                    selectedImageIds = emptySet(),
                    selectionBoundsWorld = bounds,
                    selectedTextId = null,
                    editingTextId = null,
                    selectedImageId = null
                )
            }
            return
        }

        // Check ink strokes
        val hitStroke = s.strokes.lastOrNull { stroke ->
            StrokeRenderer.hitTestStroke(stroke, worldX, worldY, 14f)
        }
        if (hitStroke != null) {
            val bounds = CanvasSelectionHelper.computeSelectionBounds(
                strokes = s.strokes,
                selectedStrokeIds = setOf(hitStroke.id),
                texts = s.texts,
                selectedTextIds = emptySet(),
                images = s.images,
                selectedImageIds = emptySet(),
                textLayouts = layoutsSnapshot
            )
            _boardState.update {
                it.copy(
                    selectedStrokeIds = setOf(hitStroke.id),
                    selectedTextIds = emptySet(),
                    selectedImageIds = emptySet(),
                    selectionBoundsWorld = bounds,
                    selectedTextId = null,
                    editingTextId = null,
                    selectedImageId = null
                )
            }
            return
        }

        // Check placed images
        val hitImg = s.images.lastOrNull { it.bounds().contains(pt) }
        if (hitImg != null) {
            val bounds = CanvasSelectionHelper.computeSelectionBounds(
                strokes = s.strokes,
                selectedStrokeIds = emptySet(),
                texts = s.texts,
                selectedTextIds = emptySet(),
                images = s.images,
                selectedImageIds = setOf(hitImg.id),
                textLayouts = layoutsSnapshot
            )
            _boardState.update {
                it.copy(
                    selectedStrokeIds = emptySet(),
                    selectedTextIds = emptySet(),
                    selectedImageIds = setOf(hitImg.id),
                    selectionBoundsWorld = bounds,
                    selectedTextId = null,
                    editingTextId = null,
                    selectedImageId = null
                )
            }
            return
        }

        clearLassoSelection()
    }

    /**
     * Commits a freeform lasso or rectangle marquee around handwritten strokes, partial typed text
     * words/characters, or placed images. Automatically splits strokes or multi-word text boxes if
     * only part was enclosed.
     */
    fun commitLassoSelection(lassoWorldPoints: List<Offset>) {
        if (lassoWorldPoints.size < 2) {
            clearLassoSelection()
            return
        }
        val s = _boardState.value
        val now = System.currentTimeMillis()
        val layoutsSnapshot = HashMap(textWorldLayouts)
        val partition = CanvasSelectionHelper.partitionSelectionByLasso(
            rawLassoPoints = lassoWorldPoints,
            strokes = s.strokes,
            texts = s.texts,
            images = s.images,
            selectionMode = s.selectionMode,
            textLayouts = layoutsSnapshot,
            nowMs = now
        )

        if (!partition.hasSelection) {
            clearLassoSelection()
            return
        }

        if (partition.replacedItemIds.isNotEmpty()) {
            pushUndoSnapshot()
            for (oldId in partition.replacedItemIds) {
                sessionDeletedItemIds[oldId] = now
                textWorldLayouts.remove(oldId)
            }
            isDirty = true
        }

        _boardState.update { state ->
            state.copy(
                strokes = partition.updatedStrokes,
                texts = partition.updatedTexts,
                selectedStrokeIds = partition.selectedStrokeIds,
                selectedTextIds = partition.selectedTextIds,
                selectedImageIds = partition.selectedImageIds,
                selectionBoundsWorld = partition.selectionBoundsWorld,
                selectedTextId = null,
                editingTextId = null,
                selectedImageId = null,
                canUndo = undoStack.isNotEmpty(),
                canRedo = if (partition.replacedItemIds.isNotEmpty()) false else state.canRedo
            )
        }

        if (partition.replacedItemIds.isNotEmpty()) {
            scheduleDebouncedSave()
        }
    }

    /**
     * Translates all selected strokes, text parts, and images by [worldDelta].
     */
    fun moveLassoSelection(worldDelta: Offset) {
        if (worldDelta.x == 0f && worldDelta.y == 0f) return
        val s = _boardState.value
        if (!s.hasLassoSelection) return

        val now = System.currentTimeMillis()
        isDirty = true

        // Keep measured text layout coordinates synchronized with the translation delta
        for (textId in s.selectedTextIds) {
            val prev = textWorldLayouts[textId]
            if (prev != null) {
                textWorldLayouts[textId] = prev.copy(
                    x = prev.x + worldDelta.x,
                    y = prev.y + worldDelta.y,
                    boxBoundsWorld = prev.boxBoundsWorld.translate(worldDelta.x, worldDelta.y),
                    charBoundsWorld = prev.charBoundsWorld.map { it.translate(worldDelta.x, worldDelta.y) }
                )
            }
        }

        _boardState.update { state ->
            val movedStrokes = if (state.selectedStrokeIds.isEmpty()) {
                state.strokes
            } else {
                state.strokes.map { stroke ->
                    if (stroke.id in state.selectedStrokeIds) {
                        stroke.copy(
                            points = stroke.points.map { pt ->
                                pt.copy(x = pt.x + worldDelta.x, y = pt.y + worldDelta.y)
                            },
                            updatedAt = now
                        )
                    } else {
                        stroke
                    }
                }
            }

            val movedTexts = if (state.selectedTextIds.isEmpty()) {
                state.texts
            } else {
                state.texts.map { txt ->
                    if (txt.id in state.selectedTextIds) {
                        txt.copy(
                            x = txt.x + worldDelta.x,
                            y = txt.y + worldDelta.y,
                            updatedAt = now
                        )
                    } else {
                        txt
                    }
                }
            }

            val movedImages = if (state.selectedImageIds.isEmpty()) {
                state.images
            } else {
                state.images.map { img ->
                    if (img.id in state.selectedImageIds) {
                        img.copy(
                            x = img.x + worldDelta.x,
                            y = img.y + worldDelta.y,
                            updatedAt = now
                        )
                    } else {
                        img
                    }
                }
            }

            val nextBounds = state.selectionBoundsWorld?.translate(worldDelta.x, worldDelta.y)
            state.copy(
                strokes = movedStrokes,
                texts = movedTexts,
                images = movedImages,
                selectionBoundsWorld = nextBounds,
                canUndo = undoStack.isNotEmpty(),
                canRedo = false
            )
        }
        scheduleDebouncedSave()
    }

    fun deleteLassoSelection() {
        val s = _boardState.value
        if (!s.hasLassoSelection) return
        pushUndoSnapshot()
        val now = System.currentTimeMillis()
        s.selectedStrokeIds.forEach { sessionDeletedItemIds[it] = now }
        s.selectedTextIds.forEach {
            sessionDeletedItemIds[it] = now
            textWorldLayouts.remove(it)
        }
        s.selectedImageIds.forEach { sessionDeletedItemIds[it] = now }
        isDirty = true

        _boardState.update { state ->
            state.copy(
                strokes = state.strokes.filterNot { it.id in state.selectedStrokeIds },
                texts = state.texts.filterNot { it.id in state.selectedTextIds },
                images = state.images.filterNot { it.id in state.selectedImageIds },
                selectedStrokeIds = emptySet(),
                selectedTextIds = emptySet(),
                selectedImageIds = emptySet(),
                selectionBoundsWorld = null,
                canUndo = undoStack.isNotEmpty(),
                canRedo = false
            )
        }
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
        scheduleDebouncedSave()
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
