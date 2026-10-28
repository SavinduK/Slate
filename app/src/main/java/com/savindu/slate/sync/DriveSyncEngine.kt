package com.savindu.slate.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Patterns
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.DriveSyncUiState
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Thread-safe singleton coordinator for Google Drive Sync & Live Collaboration:
 * - Coordinates local `.slate` v2 files, thumbnails (`slate_<uuid>.png`), content-addressed images
 *   (`img_h_<sha256>.webp`), and cross-device deletion tombstones (`slate_tombstones.json`).
 * - Performs CRDT merges (`SlateCrdtMerger`) whenever both local and remote changed.
 * - Schedules `DriveSyncWorker` via WorkManager (`NetworkType.CONNECTED`, exponential backoff)
 *   for offline edits and background reliability.
 */
class DriveSyncEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    val repository = SlateRepository(appContext)
    val metaStore = SyncMetadataStore(appContext)
    val authManager = DriveAuthManager(appContext)
    private val restClient = DriveRestClient(authManager)

    private val _uiState = MutableStateFlow(DriveSyncUiState())
    val uiState: StateFlow<DriveSyncUiState> = _uiState.asStateFlow()

    private val _syncEvents = MutableSharedFlow<SyncNotice>(extraBufferCapacity = 8)
    val syncEvents: SharedFlow<SyncNotice> = _syncEvents.asSharedFlow()

    // Pending state while waiting for GIS consent IntentSender result
    @Volatile
    private var pendingConsentEmail: String? = null

    @Volatile
    private var pendingConsentName: String? = null

    @Volatile
    private var pendingScopeOverride: Boolean? = null

    sealed interface SyncNotice {
        data class Toast(val message: String) : SyncNotice
        data object LocalSlatesUpdated : SyncNotice
    }

    sealed interface InteractiveAuthOutcome {
        data object CompletedAndSyncing : InteractiveAuthOutcome
        data class LaunchConsentSheet(val pendingIntent: PendingIntent) : InteractiveAuthOutcome
        data class CancelledOrFailed(val message: String?) : InteractiveAuthOutcome
    }

    companion object {
        private const val TOMBSTONE_MANIFEST_NAME = "slate_tombstones.json"
        private const val SLATE_MIME = "application/octet-stream"
        private const val PNG_MIME = "image/png"
        private const val WEBP_MIME = "image/webp"
        private const val JSON_MIME = "application/json"

        @Volatile
        private var INSTANCE: DriveSyncEngine? = null

        fun getInstance(context: Context): DriveSyncEngine {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: DriveSyncEngine(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    init {
        engineScope.launch {
            val persisted = metaStore.readState()
            val signedIn = !persisted.signedInEmail.isNullOrBlank()
            val online = isNetworkConnected()
            _uiState.value = DriveSyncUiState(
                signedInEmail = persisted.signedInEmail,
                displayName = persisted.displayName,
                useDriveFileScope = persisted.useDriveFileScope,
                status = when {
                    !signedIn -> SyncStatus.SIGNED_OUT
                    !online -> SyncStatus.OFFLINE
                    else -> SyncStatus.SYNCED
                },
                lastSyncedAt = persisted.lastSyncedAt
            )
            registerConnectivityObserver()
            if (signedIn) {
                DriveSyncWorker.schedulePeriodicSync(appContext)
                if (online) {
                    syncAll(emitToastOnError = false)
                } else {
                    DriveSyncWorker.enqueueOneTimeConnected(appContext)
                }
            }
        }
    }

    private fun registerConnectivityObserver() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val cur = _uiState.value
                    if (cur.isSignedIn && cur.status == SyncStatus.OFFLINE) {
                        _uiState.update { it.copy(status = SyncStatus.SYNCED, errorMessage = null) }
                        requestBackgroundSync(emitToastOnError = false)
                    }
                }

                override fun onLost(network: Network) {
                    if (!isNetworkConnected() && _uiState.value.isSignedIn) {
                        _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Initiates interactive Sign-In + Google Drive scope authorization.
     */
    suspend fun startSignInOrScopeAuth(
        activity: Activity,
        forceDriveFileScope: Boolean? = null
    ): InteractiveAuthOutcome {
        val persisted = metaStore.readState()
        val targetScope = forceDriveFileScope ?: persisted.useDriveFileScope
        pendingScopeOverride = targetScope

        _uiState.update {
            it.copy(
                useDriveFileScope = targetScope,
                status = if (it.isSignedIn) SyncStatus.SYNCING else it.status,
                errorMessage = null
            )
        }

        val step = authManager.beginInteractiveSignInAndAuthorize(
            activity = activity,
            useDriveFileScope = targetScope,
            existingEmail = persisted.signedInEmail,
            existingDisplayName = persisted.displayName
        )

        return when (step) {
            is DriveAuthManager.AuthStepResult.Authorized -> {
                finalizeAuthorizedAccount(step.email, step.displayName, targetScope)
                InteractiveAuthOutcome.CompletedAndSyncing
            }

            is DriveAuthManager.AuthStepResult.NeedsConsentResolution -> {
                pendingConsentEmail = step.pendingEmail
                pendingConsentName = step.pendingDisplayName
                InteractiveAuthOutcome.LaunchConsentSheet(step.pendingIntent)
            }

            is DriveAuthManager.AuthStepResult.Cancelled -> {
                restoreUiStateFromDisk()
                InteractiveAuthOutcome.CancelledOrFailed(null)
            }

            is DriveAuthManager.AuthStepResult.Failed -> {
                restoreUiStateFromDisk()
                _syncEvents.tryEmit(SyncNotice.Toast(step.message))
                InteractiveAuthOutcome.CancelledOrFailed(step.message)
            }
        }
    }

    suspend fun completeConsentIntent(data: Intent?): InteractiveAuthOutcome {
        val persisted = metaStore.readState()
        val targetScope = pendingScopeOverride ?: persisted.useDriveFileScope
        val step = authManager.handleConsentIntentResult(
            data = data,
            useDriveFileScope = targetScope,
            pendingEmail = pendingConsentEmail ?: persisted.signedInEmail,
            pendingDisplayName = pendingConsentName ?: persisted.displayName
        )
        pendingConsentEmail = null
        pendingConsentName = null
        pendingScopeOverride = null

        return when (step) {
            is DriveAuthManager.AuthStepResult.Authorized -> {
                finalizeAuthorizedAccount(step.email, step.displayName, targetScope)
                InteractiveAuthOutcome.CompletedAndSyncing
            }

            is DriveAuthManager.AuthStepResult.Cancelled -> {
                restoreUiStateFromDisk()
                InteractiveAuthOutcome.CancelledOrFailed(null)
            }

            is DriveAuthManager.AuthStepResult.Failed -> {
                restoreUiStateFromDisk()
                _syncEvents.tryEmit(SyncNotice.Toast(step.message))
                InteractiveAuthOutcome.CancelledOrFailed(step.message)
            }

            is DriveAuthManager.AuthStepResult.NeedsConsentResolution -> {
                InteractiveAuthOutcome.LaunchConsentSheet(step.pendingIntent)
            }
        }
    }

    private suspend fun finalizeAuthorizedAccount(
        email: String,
        displayName: String?,
        useDriveFileScope: Boolean
    ) {
        metaStore.updateState {
            it.copy(
                signedInEmail = email,
                displayName = displayName,
                useDriveFileScope = useDriveFileScope
            )
        }
        _uiState.update {
            it.copy(
                signedInEmail = email,
                displayName = displayName,
                useDriveFileScope = useDriveFileScope,
                status = if (isNetworkConnected()) SyncStatus.SYNCING else SyncStatus.OFFLINE,
                errorMessage = null
            )
        }
        _syncEvents.tryEmit(SyncNotice.Toast("Connected to Google Drive ($email)"))
        DriveSyncWorker.schedulePeriodicSync(appContext)
        requestBackgroundSync(emitToastOnError = true)
    }

    private suspend fun restoreUiStateFromDisk() {
        val persisted = metaStore.readState()
        val signedIn = !persisted.signedInEmail.isNullOrBlank()
        _uiState.update {
            it.copy(
                signedInEmail = persisted.signedInEmail,
                displayName = persisted.displayName,
                useDriveFileScope = persisted.useDriveFileScope,
                status = when {
                    !signedIn -> SyncStatus.SIGNED_OUT
                    !isNetworkConnected() -> SyncStatus.OFFLINE
                    else -> SyncStatus.SYNCED
                }
            )
        }
    }

    /**
     * Toggles `drive.file` ("Slate" folder in My Drive) vs `drive.appdata`.
     * If signed in, requests authorization for the newly chosen scope (launching consent sheet if needed).
     */
    suspend fun setUseDriveFileScope(
        activity: Activity?,
        enabled: Boolean
    ): InteractiveAuthOutcome {
        val persisted = metaStore.readState()
        if (!persisted.signedInEmail.isNullOrBlank() && activity != null) {
            return startSignInOrScopeAuth(activity = activity, forceDriveFileScope = enabled)
        }
        metaStore.updateState { it.copy(useDriveFileScope = enabled) }
        _uiState.update { it.copy(useDriveFileScope = enabled) }
        return InteractiveAuthOutcome.CompletedAndSyncing
    }

    suspend fun signOut() {
        authManager.signOut()
        DriveSyncWorker.cancelAllSyncWork(appContext)
        val persisted = metaStore.updateState {
            it.copy(signedInEmail = null, displayName = null)
        }
        _uiState.value = DriveSyncUiState(
            signedInEmail = null,
            displayName = null,
            useDriveFileScope = persisted.useDriveFileScope,
            status = SyncStatus.SIGNED_OUT,
            lastSyncedAt = persisted.lastSyncedAt,
            errorMessage = null
        )
        _syncEvents.tryEmit(SyncNotice.Toast("Signed out of Google Drive"))
    }

    fun onLocalSlateSaved(slateId: String) {
        engineScope.launch {
            metaStore.markSlateDirty(slateId)
            val cur = metaStore.readState()
            if (!cur.signedInEmail.isNullOrBlank()) {
                if (isNetworkConnected()) {
                    syncAll(emitToastOnError = false)
                } else {
                    _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                    DriveSyncWorker.enqueueOneTimeConnected(appContext)
                }
            }
        }
    }

    fun onLocalSlateDeleted(slateId: String) {
        engineScope.launch {
            metaStore.recordLocalSlateDeletion(slateId, System.currentTimeMillis())
            val cur = metaStore.readState()
            if (!cur.signedInEmail.isNullOrBlank()) {
                if (isNetworkConnected()) {
                    syncAll(emitToastOnError = false)
                } else {
                    _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                    DriveSyncWorker.enqueueOneTimeConnected(appContext)
                }
            }
        }
    }

    fun requestBackgroundSync(emitToastOnError: Boolean = false) {
        engineScope.launch {
            syncAll(emitToastOnError = emitToastOnError)
        }
    }

    /**
     * Full two-way Google Drive sync with CRDT merging, image hash deduplication, and deletion tombstones.
     * Returns true on success (or when signed out), false when retryable failure occurred (for WorkManager).
     */
    suspend fun syncAll(emitToastOnError: Boolean = false): Boolean {
        val initialMeta = metaStore.readState()
        val email = initialMeta.signedInEmail
        if (email.isNullOrBlank()) {
            _uiState.update { it.copy(status = SyncStatus.SIGNED_OUT) }
            return true
        }

        if (!isNetworkConnected()) {
            _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
            DriveSyncWorker.enqueueOneTimeConnected(appContext)
            if (emitToastOnError) {
                _syncEvents.tryEmit(SyncNotice.Toast("Offline — changes queued for sync"))
            }
            return false
        }

        _uiState.update { it.copy(status = SyncStatus.SYNCING, errorMessage = null) }

        return syncMutex.withLock {
            try {
                var state = metaStore.readState()
                val activeEmail = state.signedInEmail ?: return@withLock true
                val useDriveFile = state.useDriveFileScope
                var space = state.activeSpace()

                // 1. Resolve "Slate" folder when using drive.file scope
                val folderId = if (useDriveFile) {
                    val resolved = restClient.getOrCreateSlateFolder(activeEmail, space.slateFolderId)
                    if (resolved != space.slateFolderId) {
                        space = space.copy(slateFolderId = resolved)
                        state = metaStore.updateState { it.withActiveSpace(space) }
                    }
                    resolved
                } else {
                    null
                }

                // 2. Flush queued Drive trash operations from offline deletions
                if (space.pendingTrashFileIds.isNotEmpty()) {
                    for (trashId in space.pendingTrashFileIds) {
                        restClient.trashOrDeleteFile(trashId, useDriveFile, activeEmail)
                    }
                    space = space.copy(pendingTrashFileIds = emptySet())
                }

                // 3. List all active files in the Drive space (including sharedWithMe slates in drive.file mode)
                val remoteFiles = restClient.listAllFiles(useDriveFile, activeEmail, folderId)

                var remoteTombstoneFile: DriveRestClient.RemoteDriveFile? = null
                val remoteSlateFiles = LinkedHashMap<String, DriveRestClient.RemoteDriveFile>()
                val remoteThumbFiles = LinkedHashMap<String, DriveRestClient.RemoteDriveFile>()
                val remoteImageFiles = LinkedHashMap<String, DriveRestClient.RemoteDriveFile>()

                for (rf in remoteFiles) {
                    when {
                        rf.name == TOMBSTONE_MANIFEST_NAME -> {
                            if (remoteTombstoneFile == null || rf.modifiedTimeMs > remoteTombstoneFile!!.modifiedTimeMs) {
                                remoteTombstoneFile = rf
                            }
                        }

                        rf.name.endsWith(".slate") -> {
                            val sId = SlateRepository.extractSlateIdFromFileName(rf.name) ?: continue
                            val prev = remoteSlateFiles[sId]
                            if (prev == null || rf.modifiedTimeMs > prev.modifiedTimeMs) {
                                remoteSlateFiles[sId] = rf
                            }
                        }

                        rf.name.startsWith("slate_") && rf.name.endsWith(".png") -> {
                            val sId = rf.name.removePrefix("slate_").removeSuffix(".png")
                            if (sId.isNotBlank()) {
                                remoteThumbFiles[sId] = rf
                            }
                        }

                        rf.name.startsWith("img_") -> {
                            remoteImageFiles[rf.name] = rf
                        }
                    }
                }

                // 4. Reconcile slate deletion tombstones manifest across devices
                val mergedDeletedSlates = LinkedHashMap<String, Long>(space.deletedSlates)
                var remoteTombstonesNeedUpload = false
                if (remoteTombstoneFile != null) {
                    val remoteTombMap = downloadTombstoneMap(
                        fileId = remoteTombstoneFile!!.id,
                        useDriveFile = useDriveFile,
                        email = activeEmail
                    )
                    for ((delId, delTs) in remoteTombMap) {
                        val curTs = mergedDeletedSlates[delId]
                        if (curTs == null || delTs > curTs) {
                            mergedDeletedSlates[delId] = delTs
                        }
                    }
                    if (mergedDeletedSlates != remoteTombMap) {
                        remoteTombstonesNeedUpload = true
                    }
                } else if (mergedDeletedSlates.isNotEmpty()) {
                    remoteTombstonesNeedUpload = true
                }

                var tombstoneFileId = remoteTombstoneFile?.id ?: space.tombstoneFileId
                if (remoteTombstonesNeedUpload) {
                    val uploadedTomb = uploadTombstoneMap(
                        tombstones = mergedDeletedSlates,
                        existingFileId = remoteTombstoneFile?.id,
                        useDriveFile = useDriveFile,
                        email = activeEmail,
                        folderId = folderId
                    )
                    tombstoneFileId = uploadedTomb.id
                }

                // Track known content-addressed image uploads so each hash is uploaded ONLY ONCE
                val uploadedImages = LinkedHashMap<String, String>(space.uploadedImages)
                for ((imgName, rf) in remoteImageFiles) {
                    uploadedImages[imgName] = rf.id
                }

                val isDarkCanvas = repository.loadPreferences().darkModeOverride == true
                val localSummaries = repository.listSlates()
                val localIds = localSummaries.map { it.id }.toSet()

                val allSlateIds = LinkedHashSet<String>().apply {
                    addAll(localIds)
                    addAll(remoteSlateFiles.keys)
                    addAll(space.records.keys)
                }

                val updatedRecords = LinkedHashMap<String, SyncMetadataStore.SlateSyncRecord>(space.records)
                var anyLocalListMutated = false

                for (slateId in allSlateIds) {
                    val remoteFile = remoteSlateFiles[slateId]
                    val remoteThumb = remoteThumbFiles[slateId]
                    val prevRecord = updatedRecords[slateId]
                    val localDoc = repository.loadSlate(slateId)
                    val deletedAt = mergedDeletedSlates[slateId]

                    // Check cross-device deletion tombstone first
                    if (deletedAt != null) {
                        if (localDoc != null && localDoc.updatedAt <= deletedAt) {
                            repository.deleteSlate(slateId)
                            anyLocalListMutated = true
                            if (remoteFile != null) {
                                restClient.trashOrDeleteFile(remoteFile.id, useDriveFile, activeEmail)
                            }
                            if (remoteThumb != null) {
                                restClient.trashOrDeleteFile(remoteThumb.id, useDriveFile, activeEmail)
                            }
                            updatedRecords.remove(slateId)
                            continue
                        } else if (localDoc == null) {
                            if (remoteFile != null) {
                                restClient.trashOrDeleteFile(remoteFile.id, useDriveFile, activeEmail)
                            }
                            if (remoteThumb != null) {
                                restClient.trashOrDeleteFile(remoteThumb.id, useDriveFile, activeEmail)
                            }
                            updatedRecords.remove(slateId)
                            continue
                        }
                    }

                    // Check if previously synced slate was trashed directly in Drive
                    if (remoteFile == null && prevRecord?.driveFileId != null && localDoc != null) {
                        val localEditedSinceSync =
                            prevRecord.dirtyOffline || localDoc.version > prevRecord.lastSyncedLocalVersion
                        if (!localEditedSinceSync) {
                            repository.deleteSlate(slateId)
                            anyLocalListMutated = true
                            updatedRecords.remove(slateId)
                            continue
                        }
                    }

                    if (localDoc != null && remoteFile == null) {
                        // Upload new local slate -> Drive
                        ensureDocImagesUploaded(
                            doc = localDoc,
                            uploadedImages = uploadedImages,
                            useDriveFile = useDriveFile,
                            email = activeEmail,
                            folderId = folderId
                        )
                        val uploadedSlate = restClient.uploadLocalFile(
                            localFile = repository.getSlateBinaryFile(slateId),
                            remoteName = SlateRepository.slateDriveFileName(slateId),
                            mimeType = SLATE_MIME,
                            existingFileId = null,
                            useDriveFileScope = useDriveFile,
                            signedInEmail = activeEmail,
                            parentFolderId = folderId
                        )
                        val uploadedThumb = uploadThumbnailIfExists(
                            slateId = slateId,
                            existingThumbId = remoteThumb?.id,
                            useDriveFile = useDriveFile,
                            email = activeEmail,
                            folderId = folderId
                        )
                        updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                            slateId = slateId,
                            driveFileId = uploadedSlate.id,
                            thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                            lastSyncedLocalVersion = localDoc.version,
                            lastSyncedRemoteModifiedMs = uploadedSlate.modifiedTimeMs,
                            dirtyOffline = false,
                            collaborators = prevRecord?.collaborators.orEmpty()
                        )
                    } else if (localDoc == null && remoteFile != null) {
                        // Download new remote / shared slate -> Local
                        val remoteBytes = restClient.downloadFileBytes(
                            fileId = remoteFile.id,
                            useDriveFileScope = useDriveFile,
                            signedInEmail = activeEmail
                        )
                        val downloadedDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                        if (downloadedDoc != null) {
                            ensureDocImagesDownloaded(
                                doc = downloadedDoc,
                                remoteImageFiles = remoteImageFiles,
                                uploadedImages = uploadedImages,
                                useDriveFile = useDriveFile,
                                email = activeEmail
                            )
                            if (remoteThumb != null) {
                                try {
                                    val thumbBytes = restClient.downloadFileBytes(
                                        fileId = remoteThumb.id,
                                        useDriveFileScope = useDriveFile,
                                        signedInEmail = activeEmail
                                    )
                                    repository.saveDownloadedThumbnailBytes(slateId, thumbBytes)
                                } catch (_: Exception) {
                                }
                            }
                            repository.saveSlate(
                                doc = downloadedDoc,
                                isDarkCanvas = isDarkCanvas,
                                preserveExactVersion = true
                            )
                            anyLocalListMutated = true
                            updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                slateId = slateId,
                                driveFileId = remoteFile.id,
                                thumbDriveFileId = remoteThumb?.id,
                                lastSyncedLocalVersion = downloadedDoc.version,
                                lastSyncedRemoteModifiedMs = remoteFile.modifiedTimeMs,
                                dirtyOffline = false,
                                collaborators = prevRecord?.collaborators.orEmpty()
                            )
                        }
                    } else if (localDoc != null && remoteFile != null) {
                        val localChanged = prevRecord == null ||
                            prevRecord.dirtyOffline ||
                            localDoc.version > prevRecord.lastSyncedLocalVersion
                        val remoteChanged = prevRecord == null ||
                            remoteFile.modifiedTimeMs > (prevRecord.lastSyncedRemoteModifiedMs + 500L)

                        when {
                            !localChanged && !remoteChanged -> {
                                ensureDocImagesDownloaded(
                                    doc = localDoc,
                                    remoteImageFiles = remoteImageFiles,
                                    uploadedImages = uploadedImages,
                                    useDriveFile = useDriveFile,
                                    email = activeEmail
                                )
                                updatedRecords[slateId] = prevRecord.copy(
                                    driveFileId = remoteFile.id,
                                    thumbDriveFileId = remoteThumb?.id ?: prevRecord.thumbDriveFileId,
                                    dirtyOffline = false
                                )
                            }

                            localChanged && !remoteChanged -> {
                                // Local is strictly newer -> upload
                                ensureDocImagesUploaded(
                                    doc = localDoc,
                                    uploadedImages = uploadedImages,
                                    useDriveFile = useDriveFile,
                                    email = activeEmail,
                                    folderId = folderId
                                )
                                val uploadedSlate = restClient.uploadLocalFile(
                                    localFile = repository.getSlateBinaryFile(slateId),
                                    remoteName = SlateRepository.slateDriveFileName(slateId),
                                    mimeType = SLATE_MIME,
                                    existingFileId = remoteFile.id,
                                    useDriveFileScope = useDriveFile,
                                    signedInEmail = activeEmail,
                                    parentFolderId = folderId
                                )
                                val uploadedThumb = uploadThumbnailIfExists(
                                    slateId = slateId,
                                    existingThumbId = remoteThumb?.id ?: prevRecord?.thumbDriveFileId,
                                    useDriveFile = useDriveFile,
                                    email = activeEmail,
                                    folderId = folderId
                                )
                                updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                    slateId = slateId,
                                    driveFileId = uploadedSlate.id,
                                    thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                                    lastSyncedLocalVersion = localDoc.version,
                                    lastSyncedRemoteModifiedMs = uploadedSlate.modifiedTimeMs,
                                    dirtyOffline = false,
                                    collaborators = prevRecord?.collaborators.orEmpty()
                                )
                            }

                            !localChanged && remoteChanged -> {
                                // Remote is strictly newer -> download
                                val remoteBytes = restClient.downloadFileBytes(
                                    fileId = remoteFile.id,
                                    useDriveFileScope = useDriveFile,
                                    signedInEmail = activeEmail
                                )
                                val remoteDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                                if (remoteDoc != null) {
                                    ensureDocImagesDownloaded(
                                        doc = remoteDoc,
                                        remoteImageFiles = remoteImageFiles,
                                        uploadedImages = uploadedImages,
                                        useDriveFile = useDriveFile,
                                        email = activeEmail
                                    )
                                    repository.saveSlate(
                                        doc = remoteDoc,
                                        isDarkCanvas = isDarkCanvas,
                                        preserveExactVersion = true
                                    )
                                    anyLocalListMutated = true
                                    updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                        slateId = slateId,
                                        driveFileId = remoteFile.id,
                                        thumbDriveFileId = remoteThumb?.id ?: prevRecord.thumbDriveFileId,
                                        lastSyncedLocalVersion = remoteDoc.version,
                                        lastSyncedRemoteModifiedMs = remoteFile.modifiedTimeMs,
                                        dirtyOffline = false,
                                        collaborators = prevRecord.collaborators
                                    )
                                }
                            }

                            else -> {
                                // BOTH local & remote changed -> CRDT Merge (set union + tombstones + LWW)!
                                val remoteBytes = restClient.downloadFileBytes(
                                    fileId = remoteFile.id,
                                    useDriveFileScope = useDriveFile,
                                    signedInEmail = activeEmail
                                )
                                val remoteDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                                if (remoteDoc != null) {
                                    val mergedDoc = SlateCrdtMerger.mergeDocuments(localDoc, remoteDoc)
                                    ensureDocImagesDownloaded(
                                        doc = mergedDoc,
                                        remoteImageFiles = remoteImageFiles,
                                        uploadedImages = uploadedImages,
                                        useDriveFile = useDriveFile,
                                        email = activeEmail
                                    )
                                    ensureDocImagesUploaded(
                                        doc = mergedDoc,
                                        uploadedImages = uploadedImages,
                                        useDriveFile = useDriveFile,
                                        email = activeEmail,
                                        folderId = folderId
                                    )
                                    repository.saveSlate(
                                        doc = mergedDoc,
                                        isDarkCanvas = isDarkCanvas,
                                        preserveExactVersion = true
                                    )
                                    anyLocalListMutated = true

                                    val uploadedMerged = if (SlateCrdtMerger.hasContentDifference(mergedDoc, remoteDoc)) {
                                        restClient.uploadLocalFile(
                                            localFile = repository.getSlateBinaryFile(slateId),
                                            remoteName = SlateRepository.slateDriveFileName(slateId),
                                            mimeType = SLATE_MIME,
                                            existingFileId = remoteFile.id,
                                            useDriveFileScope = useDriveFile,
                                            signedInEmail = activeEmail,
                                            parentFolderId = folderId
                                        )
                                    } else {
                                        remoteFile
                                    }
                                    val uploadedThumb = uploadThumbnailIfExists(
                                        slateId = slateId,
                                        existingThumbId = remoteThumb?.id ?: prevRecord?.thumbDriveFileId,
                                        useDriveFile = useDriveFile,
                                        email = activeEmail,
                                        folderId = folderId
                                    )
                                    updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                        slateId = slateId,
                                        driveFileId = uploadedMerged.id,
                                        thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                                        lastSyncedLocalVersion = mergedDoc.version,
                                        lastSyncedRemoteModifiedMs = uploadedMerged.modifiedTimeMs,
                                        dirtyOffline = false,
                                        collaborators = prevRecord?.collaborators.orEmpty()
                                    )
                                }
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                val finalSpace = space.copy(
                    slateFolderId = folderId,
                    tombstoneFileId = tombstoneFileId,
                    records = updatedRecords,
                    uploadedImages = uploadedImages,
                    deletedSlates = mergedDeletedSlates,
                    pendingTrashFileIds = emptySet()
                )
                metaStore.updateState {
                    it.withActiveSpace(finalSpace).copy(lastSyncedAt = now)
                }

                _uiState.update {
                    it.copy(
                        status = SyncStatus.SYNCED,
                        lastSyncedAt = now,
                        errorMessage = null
                    )
                }

                if (anyLocalListMutated) {
                    _syncEvents.tryEmit(SyncNotice.LocalSlatesUpdated)
                }
                true
            } catch (err: DriveRestClient.DriveException) {
                handleDriveException(err, emitToastOnError)
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: "Drive sync error"
                _uiState.update { it.copy(status = SyncStatus.ERROR, errorMessage = msg) }
                if (emitToastOnError) {
                    _syncEvents.tryEmit(SyncNotice.Toast(msg))
                }
                false
            }
        }
    }

    /**
     * Triggered every 30 seconds while a board is open so collaborators see live CRDT merges
     * without overwriting in-progress strokes or losing viewport position.
     */
    suspend fun pollAndMergeOpenBoard(
        slateId: String,
        currentInMemoryDoc: SlateDocument,
        hasUnsavedInMemoryEdits: Boolean,
        isDarkCanvas: Boolean
    ): SlateDocument? {
        val meta = metaStore.readState()
        val email = meta.signedInEmail ?: return null
        if (!isNetworkConnected()) return null

        val space = meta.activeSpace()
        val record = space.records[slateId]
        if (record?.driveFileId == null) {
            // Slate hasn't been registered on Drive yet; run standard background sync
            syncAll(emitToastOnError = false)
            val reloaded = repository.loadSlate(slateId)
            return if (reloaded != null && SlateCrdtMerger.hasContentDifference(reloaded, currentInMemoryDoc)) {
                reloaded
            } else {
                null
            }
        }

        return syncMutex.withLock {
            try {
                val freshMeta = metaStore.readState()
                val activeSpace = freshMeta.activeSpace()
                val rec = activeSpace.records[slateId] ?: return@withLock null
                val driveFileId = rec.driveFileId ?: return@withLock null
                val useDriveFile = freshMeta.useDriveFileScope

                val remoteMeta = restClient.getSingleFileMetadata(
                    fileId = driveFileId,
                    useDriveFileScope = useDriveFile,
                    signedInEmail = email
                ) ?: return@withLock null

                if (remoteMeta.trashed) return@withLock null

                val remoteChanged = remoteMeta.modifiedTimeMs > (rec.lastSyncedRemoteModifiedMs + 500L)
                val diskDoc = repository.loadSlate(slateId)
                val baseLocalDoc = if (hasUnsavedInMemoryEdits) {
                    currentInMemoryDoc.copy(
                        version = (diskDoc?.version ?: currentInMemoryDoc.version) + 1L,
                        deletedItemIds = diskDoc?.deletedItemIds.orEmpty() + currentInMemoryDoc.deletedItemIds
                    )
                } else {
                    diskDoc ?: currentInMemoryDoc
                }
                val localChanged = hasUnsavedInMemoryEdits ||
                    rec.dirtyOffline ||
                    baseLocalDoc.version > rec.lastSyncedLocalVersion

                if (!remoteChanged && !localChanged) {
                    return@withLock null
                }

                val uploadedImages = LinkedHashMap<String, String>(activeSpace.uploadedImages)

                if (remoteChanged) {
                    val remoteBytes = restClient.downloadFileBytes(driveFileId, useDriveFile, email)
                    val remoteDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                        ?: return@withLock null

                    val merged = if (localChanged) {
                        SlateCrdtMerger.mergeDocuments(baseLocalDoc, remoteDoc)
                    } else {
                        remoteDoc
                    }

                    // Download any new images placed by collaborators
                    if (merged.images.any { !repository.getImageFile(it.fileName).exists() }) {
                        val allRemote = restClient.listAllFiles(
                            useDriveFile,
                            email,
                            activeSpace.slateFolderId
                        )
                        val remoteImgMap = allRemote.filter { it.name.startsWith("img_") }
                            .associateBy { it.name }
                        ensureDocImagesDownloaded(merged, remoteImgMap, uploadedImages, useDriveFile, email)
                    }

                    repository.saveSlate(merged, isDarkCanvas, preserveExactVersion = true)

                    val finalRemoteMeta = if (localChanged && SlateCrdtMerger.hasContentDifference(merged, remoteDoc)) {
                        ensureDocImagesUploaded(
                            doc = merged,
                            uploadedImages = uploadedImages,
                            useDriveFile = useDriveFile,
                            email = email,
                            folderId = activeSpace.slateFolderId
                        )
                        restClient.uploadLocalFile(
                            localFile = repository.getSlateBinaryFile(slateId),
                            remoteName = SlateRepository.slateDriveFileName(slateId),
                            mimeType = SLATE_MIME,
                            existingFileId = driveFileId,
                            useDriveFileScope = useDriveFile,
                            signedInEmail = email,
                            parentFolderId = activeSpace.slateFolderId
                        )
                    } else {
                        remoteMeta
                    }

                    val updatedRec = rec.copy(
                        lastSyncedLocalVersion = merged.version,
                        lastSyncedRemoteModifiedMs = finalRemoteMeta.modifiedTimeMs,
                        dirtyOffline = false
                    )
                    val nextSpace = activeSpace.copy(
                        records = activeSpace.records + (slateId to updatedRec),
                        uploadedImages = uploadedImages
                    )
                    val now = System.currentTimeMillis()
                    metaStore.updateState { it.withActiveSpace(nextSpace).copy(lastSyncedAt = now) }
                    _uiState.update { it.copy(status = SyncStatus.SYNCED, lastSyncedAt = now) }
                    _syncEvents.tryEmit(SyncNotice.LocalSlatesUpdated)
                    return@withLock merged
                } else {
                    // Only local changed during open session -> push quietly
                    val savedLocal = repository.saveSlate(
                        baseLocalDoc,
                        isDarkCanvas,
                        preserveExactVersion = !hasUnsavedInMemoryEdits
                    )
                    ensureDocImagesUploaded(
                        doc = savedLocal,
                        uploadedImages = uploadedImages,
                        useDriveFile = useDriveFile,
                        email = email,
                        folderId = activeSpace.slateFolderId
                    )
                    val uploaded = restClient.uploadLocalFile(
                        localFile = repository.getSlateBinaryFile(slateId),
                        remoteName = SlateRepository.slateDriveFileName(slateId),
                        mimeType = SLATE_MIME,
                        existingFileId = driveFileId,
                        useDriveFileScope = useDriveFile,
                        signedInEmail = email,
                        parentFolderId = activeSpace.slateFolderId
                    )
                    val updatedRec = rec.copy(
                        lastSyncedLocalVersion = savedLocal.version,
                        lastSyncedRemoteModifiedMs = uploaded.modifiedTimeMs,
                        dirtyOffline = false
                    )
                    val nextSpace = activeSpace.copy(
                        records = activeSpace.records + (slateId to updatedRec),
                        uploadedImages = uploadedImages
                    )
                    val now = System.currentTimeMillis()
                    metaStore.updateState { it.withActiveSpace(nextSpace).copy(lastSyncedAt = now) }
                    _uiState.update { it.copy(status = SyncStatus.SYNCED, lastSyncedAt = now) }
                    return@withLock null
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Shares `slate_<uuid>.slate` (plus its referenced hashed images and thumbnail) with [collaboratorEmail]
     * via the Google Drive Permissions v3 API (requires `drive.file` scope).
     */
    suspend fun shareSlateWithCollaborator(
        slateId: String,
        collaboratorEmail: String
    ): Result<String> {
        val trimmed = collaboratorEmail.trim()
        if (trimmed.isEmpty() || !Patterns.EMAIL_ADDRESS.matcher(trimmed).matches()) {
            val msg = "Please enter a valid collaborator email"
            _syncEvents.tryEmit(SyncNotice.Toast(msg))
            return Result.failure(IllegalArgumentException(msg))
        }

        val initial = metaStore.readState()
        val email = initial.signedInEmail
        if (email.isNullOrBlank() || !initial.useDriveFileScope) {
            val msg = "Enable Google Drive with drive.file to share slates"
            _syncEvents.tryEmit(SyncNotice.Toast(msg))
            return Result.failure(IllegalStateException(msg))
        }

        if (!isNetworkConnected()) {
            val msg = "Connect to the internet to invite a collaborator"
            _syncEvents.tryEmit(SyncNotice.Toast(msg))
            return Result.failure(IllegalStateException(msg))
        }

        // First make sure the slate & its hashed images exist on Drive in the "Slate" folder
        val syncedOk = syncAll(emitToastOnError = true)
        if (!syncedOk) {
            return Result.failure(IllegalStateException("Could not sync slate to Drive before sharing"))
        }

        return syncMutex.withLock {
            try {
                val state = metaStore.readState()
                val space = state.driveFileSpace
                val rec = space.records[slateId]
                val driveFileId = rec?.driveFileId
                    ?: throw DriveRestClient.DriveException.NotFound("Slate file not found on Google Drive")

                // Grant writer permission on the main slate_<uuid>.slate file
                restClient.addCollaboratorPermission(
                    fileId = driveFileId,
                    collaboratorEmail = trimmed,
                    signedInEmail = email
                )

                // Also grant access on referenced content-addressed images & thumbnail so collaborator renders them
                val doc = repository.loadSlate(slateId)
                doc?.images?.forEach { img ->
                    val imgDriveId = space.uploadedImages[img.fileName]
                    if (!imgDriveId.isNullOrBlank()) {
                        try {
                            restClient.addCollaboratorPermission(imgDriveId, trimmed, email)
                        } catch (_: Throwable) {
                        }
                    }
                }
                rec.thumbDriveFileId?.let { thumbId ->
                    try {
                        restClient.addCollaboratorPermission(thumbId, trimmed, email)
                    } catch (_: Throwable) {
                    }
                }

                val updatedCollabs = (rec.collaborators + trimmed).distinct()
                val updatedRec = rec.copy(collaborators = updatedCollabs)
                metaStore.updateState {
                    it.copy(
                        driveFileSpace = space.copy(
                            records = space.records + (slateId to updatedRec)
                        )
                    )
                }

                val successMsg = "Shared slate with $trimmed"
                _syncEvents.tryEmit(SyncNotice.Toast(successMsg))
                Result.success(successMsg)
            } catch (e: DriveRestClient.DriveException) {
                val msg = e.message ?: "Unable to share slate"
                _syncEvents.tryEmit(SyncNotice.Toast(msg))
                Result.failure(e)
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: "Unable to share slate"
                _syncEvents.tryEmit(SyncNotice.Toast(msg))
                Result.failure(t)
            }
        }
    }

    private suspend fun ensureDocImagesUploaded(
        doc: SlateDocument,
        uploadedImages: MutableMap<String, String>,
        useDriveFile: Boolean,
        email: String,
        folderId: String?
    ) {
        for (img in doc.images) {
            if (uploadedImages.containsKey(img.fileName)) continue
            val localImgFile = repository.getImageFile(img.fileName)
            if (!localImgFile.exists() || localImgFile.length() == 0L) continue
            val uploaded = restClient.uploadLocalFile(
                localFile = localImgFile,
                remoteName = img.fileName,
                mimeType = WEBP_MIME,
                existingFileId = null,
                useDriveFileScope = useDriveFile,
                signedInEmail = email,
                parentFolderId = folderId
            )
            uploadedImages[img.fileName] = uploaded.id
        }
    }

    private suspend fun ensureDocImagesDownloaded(
        doc: SlateDocument,
        remoteImageFiles: Map<String, DriveRestClient.RemoteDriveFile>,
        uploadedImages: MutableMap<String, String>,
        useDriveFile: Boolean,
        email: String
    ) {
        for (img in doc.images) {
            val localFile = repository.getImageFile(img.fileName)
            if (localFile.exists() && localFile.length() > 0L) continue
            val remoteId = remoteImageFiles[img.fileName]?.id ?: uploadedImages[img.fileName]
            if (!remoteId.isNullOrBlank()) {
                try {
                    val bytes = restClient.downloadFileBytes(remoteId, useDriveFile, email)
                    repository.saveDownloadedImageBytes(img.fileName, bytes)
                    uploadedImages[img.fileName] = remoteId
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun uploadThumbnailIfExists(
        slateId: String,
        existingThumbId: String?,
        useDriveFile: Boolean,
        email: String,
        folderId: String?
    ): DriveRestClient.RemoteDriveFile? {
        val thumbFile = repository.getThumbnailFile(slateId)
        if (!thumbFile.exists() || thumbFile.length() == 0L) return null
        return try {
            restClient.uploadLocalFile(
                localFile = thumbFile,
                remoteName = SlateRepository.thumbDriveFileName(slateId),
                mimeType = PNG_MIME,
                existingFileId = existingThumbId,
                useDriveFileScope = useDriveFile,
                signedInEmail = email,
                parentFolderId = folderId
            )
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadTombstoneMap(
        fileId: String,
        useDriveFile: Boolean,
        email: String
    ): Map<String, Long> {
        return try {
            val bytes = restClient.downloadFileBytes(fileId, useDriveFile, email)
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            val obj = root.optJSONObject("deletedSlates") ?: return emptyMap()
            val out = LinkedHashMap<String, Long>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = obj.optLong(k, 0L)
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private suspend fun uploadTombstoneMap(
        tombstones: Map<String, Long>,
        existingFileId: String?,
        useDriveFile: Boolean,
        email: String,
        folderId: String?
    ): DriveRestClient.RemoteDriveFile {
        val delObj = JSONObject()
        for ((k, v) in tombstones) {
            delObj.put(k, v)
        }
        val payload = JSONObject()
            .put("deletedSlates", delObj)
            .toString()
            .toByteArray(Charsets.UTF_8)

        return restClient.uploadBytes(
            bytes = payload,
            remoteName = TOMBSTONE_MANIFEST_NAME,
            mimeType = JSON_MIME,
            existingFileId = existingFileId,
            useDriveFileScope = useDriveFile,
            signedInEmail = email,
            parentFolderId = folderId
        )
    }

    private fun handleDriveException(
        err: DriveRestClient.DriveException,
        emitToast: Boolean
    ): Boolean {
        return when (err) {
            is DriveRestClient.DriveException.NetworkOffline -> {
                _uiState.update { it.copy(status = SyncStatus.OFFLINE, errorMessage = err.message) }
                DriveSyncWorker.enqueueOneTimeConnected(appContext)
                if (emitToast) {
                    _syncEvents.tryEmit(SyncNotice.Toast("Offline — changes queued for sync"))
                }
                false
            }

            is DriveRestClient.DriveException.QuotaExceeded -> {
                val msg = err.message ?: "Google Drive storage quota full"
                _uiState.update { it.copy(status = SyncStatus.ERROR, errorMessage = msg) }
                _syncEvents.tryEmit(SyncNotice.Toast(msg))
                true // Non-retryable until user frees Drive quota
            }

            is DriveRestClient.DriveException.AuthExpired -> {
                val msg = "Drive permission needed — tap Sync to reconnect"
                _uiState.update { it.copy(status = SyncStatus.ERROR, errorMessage = msg) }
                if (emitToast) {
                    _syncEvents.tryEmit(SyncNotice.Toast(msg))
                }
                true
            }

            else -> {
                val msg = err.message ?: "Google Drive sync error"
                _uiState.update { it.copy(status = SyncStatus.ERROR, errorMessage = msg) }
                DriveSyncWorker.enqueueOneTimeConnected(appContext)
                if (emitToast) {
                    _syncEvents.tryEmit(SyncNotice.Toast(msg))
                }
                false
            }
        }
    }
}
