package com.savindu.slate.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.savindu.slate.data.SlateRepository
import com.savindu.slate.model.DriveSyncUiState
import com.savindu.slate.model.SlateDocument
import com.savindu.slate.model.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe singleton coordinator for Google Drive Sync (`drive.file`, `"Slate"` folder):
 * - Coordinates local `.slate` v2 files, thumbnails (`slate_<uuid>.png`), content-addressed images
 *   (`img_h_<sha256>.webp`), and cross-device deletion tombstones (`slate_tombstones.json`).
 * - Performs CRDT merges (`SlateCrdtMerger`) whenever both local and remote changed.
 * - Guarantees newly created and edited slates upload reliably as soon as internet is available via
 *   both live `ConnectivityManager.NetworkCallback` and `DriveSyncWorker` (`WorkManager`).
 */
class DriveSyncEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val followUpSyncRequested = AtomicBoolean(false)

    val repository = SlateRepository(appContext)
    val metaStore = SyncMetadataStore(appContext)
    val authManager = DriveAuthManager(appContext, metaStore)
    private val restClient = DriveRestClient(authManager)

    private val _uiState = MutableStateFlow(DriveSyncUiState())
    val uiState: StateFlow<DriveSyncUiState> = _uiState.asStateFlow()

    private val _syncEvents = MutableSharedFlow<SyncNotice>(extraBufferCapacity = 8)
    val syncEvents: SharedFlow<SyncNotice> = _syncEvents.asSharedFlow()

    // Pending state while waiting for GIS IntentSender or fallback Activity result
    @Volatile
    private var pendingConsentEmail: String? = null

    @Volatile
    private var pendingConsentName: String? = null

    @Volatile
    private var pendingFallbackIsGoogleSignInPicker: Boolean = true

    sealed interface SyncNotice {
        data class Toast(val message: String) : SyncNotice
        data object LocalSlatesUpdated : SyncNotice
    }

    sealed interface InteractiveAuthOutcome {
        data object CompletedAndSyncing : InteractiveAuthOutcome
        data class LaunchConsentSheet(val pendingIntent: PendingIntent) : InteractiveAuthOutcome
        data class LaunchActivityConsent(val intent: Intent) : InteractiveAuthOutcome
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
                    syncAll(emitToastOnError = false, bypassConnectivityPrecheck = true)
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
                    engineScope.launch {
                        // Brief settle delay so Android finishes routing setup before opening HTTPS sockets
                        delay(350L)
                        val meta = metaStore.readState()
                        if (!meta.signedInEmail.isNullOrBlank()) {
                            syncAll(emitToastOnError = false, bypassConnectivityPrecheck = true)
                        }
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        val cur = _uiState.value
                        if (cur.isSignedIn && cur.status == SyncStatus.OFFLINE) {
                            requestBackgroundSync(emitToastOnError = false, bypassConnectivityPrecheck = true)
                        }
                    }
                }

                override fun onLost(network: Network) {
                    engineScope.launch {
                        delay(250L)
                        if (!isNetworkConnected() && _uiState.value.isSignedIn) {
                            _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                        }
                    }
                }
            })
        } catch (_: Throwable) {
        }
    }

    fun isNetworkConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return true
            }
        }
        // Fallback across all active networks during Wi-Fi <-> cellular handoff
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net)
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return true
            }
        }
        return false
    }

    /**
     * Initiates interactive Google Sign-In + `drive.file` authorization.
     */
    suspend fun startSignInOrScopeAuth(activity: Activity): InteractiveAuthOutcome {
        val persisted = metaStore.readState()

        _uiState.update {
            it.copy(
                status = if (it.isSignedIn) SyncStatus.SYNCING else it.status,
                errorMessage = null
            )
        }

        val step = authManager.beginInteractiveSignInAndAuthorize(
            activity = activity,
            existingEmail = persisted.signedInEmail,
            existingDisplayName = persisted.displayName
        )

        return mapAuthStepResult(step)
    }

    suspend fun completeConsentIntent(resultCode: Int, data: Intent?): InteractiveAuthOutcome {
        val persisted = metaStore.readState()
        val emailHint = pendingConsentEmail ?: persisted.signedInEmail
        val nameHint = pendingConsentName ?: persisted.displayName
        pendingConsentEmail = null
        pendingConsentName = null

        val step = authManager.handleConsentIntentResult(
            resultCode = resultCode,
            data = data,
            pendingEmail = emailHint,
            pendingDisplayName = nameHint
        )

        return mapAuthStepResult(step)
    }

    suspend fun completeFallbackActivityIntent(resultCode: Int, data: Intent?): InteractiveAuthOutcome {
        val persisted = metaStore.readState()
        val emailHint = pendingConsentEmail ?: persisted.signedInEmail
        val nameHint = pendingConsentName ?: persisted.displayName
        val isPicker = pendingFallbackIsGoogleSignInPicker
        pendingConsentEmail = null
        pendingConsentName = null

        val step = authManager.handleFallbackActivityResult(
            resultCode = resultCode,
            data = data,
            isGoogleSignInPicker = isPicker,
            pendingEmail = emailHint,
            pendingDisplayName = nameHint
        )

        return mapAuthStepResult(step)
    }

    private suspend fun mapAuthStepResult(step: DriveAuthManager.AuthStepResult): InteractiveAuthOutcome {
        return when (step) {
            is DriveAuthManager.AuthStepResult.Authorized -> {
                finalizeAuthorizedAccount(
                    email = step.email,
                    displayName = step.displayName,
                    accessToken = step.accessToken,
                    expiresAtMs = step.expiresAtMs
                )
                InteractiveAuthOutcome.CompletedAndSyncing
            }

            is DriveAuthManager.AuthStepResult.NeedsConsentResolution -> {
                pendingConsentEmail = step.pendingEmail
                pendingConsentName = step.pendingDisplayName
                InteractiveAuthOutcome.LaunchConsentSheet(step.pendingIntent)
            }

            is DriveAuthManager.AuthStepResult.NeedsActivityConsentIntent -> {
                pendingConsentEmail = step.pendingEmail
                pendingConsentName = step.pendingDisplayName
                pendingFallbackIsGoogleSignInPicker = step.isGoogleSignInPicker
                InteractiveAuthOutcome.LaunchActivityConsent(step.intent)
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

    private suspend fun finalizeAuthorizedAccount(
        email: String,
        displayName: String?,
        accessToken: String,
        expiresAtMs: Long
    ) {
        metaStore.bindAuthorizedAccount(
            email = email,
            displayName = displayName,
            accessToken = accessToken,
            tokenExpiresAtMs = expiresAtMs
        )
        _uiState.update {
            it.copy(
                signedInEmail = email,
                displayName = displayName,
                status = SyncStatus.SYNCING,
                errorMessage = null
            )
        }
        _syncEvents.tryEmit(SyncNotice.Toast("Connected to Google Drive ($email)"))
        DriveSyncWorker.schedulePeriodicSync(appContext)
        requestBackgroundSync(emitToastOnError = true, bypassConnectivityPrecheck = true)
    }

    private suspend fun restoreUiStateFromDisk() {
        val persisted = metaStore.readState()
        val signedIn = !persisted.signedInEmail.isNullOrBlank()
        _uiState.update {
            it.copy(
                signedInEmail = persisted.signedInEmail,
                displayName = persisted.displayName,
                status = when {
                    !signedIn -> SyncStatus.SIGNED_OUT
                    !isNetworkConnected() -> SyncStatus.OFFLINE
                    else -> SyncStatus.SYNCED
                }
            )
        }
    }

    suspend fun signOut() {
        authManager.signOut()
        DriveSyncWorker.cancelAllSyncWork(appContext)
        val persisted = metaStore.updateState {
            it.copy(
                signedInEmail = null,
                displayName = null,
                cachedAccessToken = null,
                cachedTokenExpiresAtMs = 0L
            )
        }
        _uiState.value = DriveSyncUiState(
            signedInEmail = null,
            displayName = null,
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
                // Always enqueue connected WorkManager backup AND attempt immediate sync if online
                DriveSyncWorker.enqueueOneTimeConnected(appContext)
                if (isNetworkConnected()) {
                    followUpSyncRequested.set(true)
                    syncAll(emitToastOnError = false, bypassConnectivityPrecheck = true)
                } else {
                    _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                }
            }
        }
    }

    fun onLocalSlateDeleted(slateId: String) {
        engineScope.launch {
            metaStore.recordLocalSlateDeletion(slateId, System.currentTimeMillis())
            val cur = metaStore.readState()
            if (!cur.signedInEmail.isNullOrBlank()) {
                DriveSyncWorker.enqueueOneTimeConnected(appContext)
                if (isNetworkConnected()) {
                    followUpSyncRequested.set(true)
                    syncAll(emitToastOnError = false, bypassConnectivityPrecheck = true)
                } else {
                    _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
                }
            }
        }
    }

    fun requestBackgroundSync(
        emitToastOnError: Boolean = false,
        bypassConnectivityPrecheck: Boolean = false
    ) {
        followUpSyncRequested.set(true)
        engineScope.launch {
            syncAll(
                emitToastOnError = emitToastOnError,
                bypassConnectivityPrecheck = bypassConnectivityPrecheck
            )
        }
    }

    /**
     * Full two-way Google Drive sync into the `"Slate"` folder (`drive.file`) with CRDT merging,
     * image hash deduplication, and deletion tombstones.
     *
     * Automatically loops if new slates were created or saved while an upload was already running.
     */
    suspend fun syncAll(
        emitToastOnError: Boolean = false,
        bypassConnectivityPrecheck: Boolean = false
    ): Boolean {
        val initialMeta = metaStore.readState()
        val email = initialMeta.signedInEmail
        if (email.isNullOrBlank()) {
            _uiState.update { it.copy(status = SyncStatus.SIGNED_OUT) }
            return true
        }

        if (!bypassConnectivityPrecheck && !isNetworkConnected()) {
            _uiState.update { it.copy(status = SyncStatus.OFFLINE) }
            DriveSyncWorker.enqueueOneTimeConnected(appContext)
            if (emitToastOnError) {
                _syncEvents.tryEmit(SyncNotice.Toast("Offline — changes queued for sync"))
            }
            return false
        }

        _uiState.update { it.copy(status = SyncStatus.SYNCING, errorMessage = null) }

        return syncMutex.withLock {
            var overallSuccess = true
            do {
                followUpSyncRequested.set(false)
                val passOk = runSingleSyncPassLocked(emitToastOnError)
                if (!passOk) {
                    overallSuccess = false
                    break
                }
            } while (followUpSyncRequested.get())
            overallSuccess
        }
    }

    private suspend fun runSingleSyncPassLocked(emitToastOnError: Boolean): Boolean {
        return try {
            var state = metaStore.readState()
            val activeEmail = state.signedInEmail ?: return true

            // 1. Resolve or create the "Slate" folder in Google Drive
            val prevFolderId = state.slateFolderId
            val folderId = restClient.getOrCreateSlateFolder(activeEmail, prevFolderId)
            val folderReplaced = !prevFolderId.isNullOrBlank() && prevFolderId != folderId

            if (folderId != prevFolderId) {
                state = metaStore.updateState { s ->
                    if (folderReplaced) {
                        // Previous "Slate" folder was deleted/replaced in Drive -> reset stale remote IDs
                        // so every local slate re-uploads cleanly into the new "Slate" folder!
                        val resetRecords = s.records.mapValues { (_, r) ->
                            r.copy(driveFileId = null, thumbDriveFileId = null, dirtyOffline = true)
                        }
                        s.copy(
                            slateFolderId = folderId,
                            tombstoneFileId = null,
                            records = resetRecords,
                            uploadedImages = emptyMap()
                        )
                    } else {
                        s.copy(slateFolderId = folderId)
                    }
                }
            }

            // 2. Flush queued Drive trash operations from offline deletions
            if (state.pendingTrashFileIds.isNotEmpty()) {
                for (trashId in state.pendingTrashFileIds) {
                    restClient.trashFile(trashId, activeEmail)
                }
                state = metaStore.updateState { it.copy(pendingTrashFileIds = emptySet()) }
            }

            // 3. List all active files in the "Slate" folder on Google Drive
            val remoteFiles = restClient.listAllFiles(activeEmail, folderId)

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
            val mergedDeletedSlates = LinkedHashMap<String, Long>(state.deletedSlates)
            var remoteTombstonesNeedUpload = false
            if (remoteTombstoneFile != null) {
                val remoteTombMap = downloadTombstoneMap(
                    fileId = remoteTombstoneFile!!.id,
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

            var tombstoneFileId = remoteTombstoneFile?.id ?: state.tombstoneFileId
            if (remoteTombstonesNeedUpload) {
                val uploadedTomb = uploadTombstoneMap(
                    tombstones = mergedDeletedSlates,
                    existingFileId = remoteTombstoneFile?.id,
                    email = activeEmail,
                    folderId = folderId
                )
                tombstoneFileId = uploadedTomb.id
            }

            // Track content-addressed image uploads present in the active "Slate" folder
            val uploadedImages = LinkedHashMap<String, String>()
            for ((imgName, rf) in remoteImageFiles) {
                uploadedImages[imgName] = rf.id
            }

            val isDarkCanvas = repository.loadPreferences().darkModeOverride == true
            val localSummaries = repository.listSlates()
            val localIds = localSummaries.map { it.id }.toSet()

            val allSlateIds = LinkedHashSet<String>().apply {
                addAll(localIds)
                addAll(remoteSlateFiles.keys)
                addAll(state.records.keys)
            }

            val updatedRecords = LinkedHashMap<String, SyncMetadataStore.SlateSyncRecord>(state.records)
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
                            restClient.trashFile(remoteFile.id, activeEmail)
                        }
                        if (remoteThumb != null) {
                            restClient.trashFile(remoteThumb.id, activeEmail)
                        }
                        updatedRecords.remove(slateId)
                        continue
                    } else if (localDoc == null) {
                        if (remoteFile != null) {
                            restClient.trashFile(remoteFile.id, activeEmail)
                        }
                        if (remoteThumb != null) {
                            restClient.trashFile(remoteThumb.id, activeEmail)
                        }
                        updatedRecords.remove(slateId)
                        continue
                    } else {
                        // Slate was re-created/saved after older tombstone -> clear stale tombstone
                        mergedDeletedSlates.remove(slateId)
                    }
                }

                // Check if previously synced slate was explicitly trashed in Drive web UI
                if (remoteFile == null && prevRecord?.driveFileId != null && localDoc != null) {
                    val localEditedSinceSync =
                        prevRecord.dirtyOffline || localDoc.version > prevRecord.lastSyncedLocalVersion
                    if (!localEditedSinceSync &&
                        restClient.isFileExplicitlyTrashed(prevRecord.driveFileId, activeEmail)
                    ) {
                        repository.deleteSlate(slateId)
                        anyLocalListMutated = true
                        updatedRecords.remove(slateId)
                        continue
                    }
                }

                if (localDoc != null && remoteFile == null) {
                    // Upload new (or missing-on-Drive) local slate -> Google Drive "Slate" folder
                    ensureDocImagesUploaded(
                        doc = localDoc,
                        uploadedImages = uploadedImages,
                        email = activeEmail,
                        folderId = folderId
                    )
                    val binaryFile = repository.getSlateBinaryFile(slateId)
                    if (!binaryFile.exists()) {
                        repository.saveSlate(localDoc, isDarkCanvas, preserveExactVersion = true)
                    }
                    val uploadedSlate = restClient.uploadLocalFile(
                        localFile = binaryFile,
                        remoteName = SlateRepository.slateDriveFileName(slateId),
                        mimeType = SLATE_MIME,
                        existingFileId = null,
                        signedInEmail = activeEmail,
                        parentFolderId = folderId
                    )
                    val uploadedThumb = uploadThumbnailIfExists(
                        slateId = slateId,
                        existingThumbId = remoteThumb?.id,
                        email = activeEmail,
                        folderId = folderId
                    )
                    updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                        slateId = slateId,
                        driveFileId = uploadedSlate.id,
                        thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                        lastSyncedLocalVersion = localDoc.version,
                        lastSyncedRemoteModifiedMs = uploadedSlate.modifiedTimeMs,
                        dirtyOffline = false
                    )
                } else if (localDoc == null && remoteFile != null) {
                    // Download new remote slate -> Local
                    val remoteBytes = restClient.downloadFileBytes(
                        fileId = remoteFile.id,
                        signedInEmail = activeEmail
                    )
                    val downloadedDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                    if (downloadedDoc != null) {
                        ensureDocImagesDownloaded(
                            doc = downloadedDoc,
                            remoteImageFiles = remoteImageFiles,
                            uploadedImages = uploadedImages,
                            email = activeEmail
                        )
                        if (remoteThumb != null) {
                            try {
                                val thumbBytes = restClient.downloadFileBytes(
                                    fileId = remoteThumb.id,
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
                            dirtyOffline = false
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
                                email = activeEmail
                            )
                            ensureDocImagesUploaded(
                                doc = localDoc,
                                uploadedImages = uploadedImages,
                                email = activeEmail,
                                folderId = folderId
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
                                email = activeEmail,
                                folderId = folderId
                            )
                            val uploadedSlate = restClient.uploadLocalFile(
                                localFile = repository.getSlateBinaryFile(slateId),
                                remoteName = SlateRepository.slateDriveFileName(slateId),
                                mimeType = SLATE_MIME,
                                existingFileId = remoteFile.id,
                                signedInEmail = activeEmail,
                                parentFolderId = folderId
                            )
                            val uploadedThumb = uploadThumbnailIfExists(
                                slateId = slateId,
                                existingThumbId = remoteThumb?.id ?: prevRecord?.thumbDriveFileId,
                                email = activeEmail,
                                folderId = folderId
                            )
                            updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                slateId = slateId,
                                driveFileId = uploadedSlate.id,
                                thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                                lastSyncedLocalVersion = localDoc.version,
                                lastSyncedRemoteModifiedMs = uploadedSlate.modifiedTimeMs,
                                dirtyOffline = false
                            )
                        }

                        !localChanged && remoteChanged -> {
                            // Remote is strictly newer -> download
                            val remoteBytes = restClient.downloadFileBytes(
                                fileId = remoteFile.id,
                                signedInEmail = activeEmail
                            )
                            val remoteDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                            if (remoteDoc != null) {
                                ensureDocImagesDownloaded(
                                    doc = remoteDoc,
                                    remoteImageFiles = remoteImageFiles,
                                    uploadedImages = uploadedImages,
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
                                    dirtyOffline = false
                                )
                            }
                        }

                        else -> {
                            // BOTH local & remote changed -> CRDT Merge (set union + tombstones + LWW)!
                            val remoteBytes = restClient.downloadFileBytes(
                                fileId = remoteFile.id,
                                signedInEmail = activeEmail
                            )
                            val remoteDoc = SlateRepository.deserializeDocumentFromBytes(remoteBytes)
                            if (remoteDoc != null) {
                                val mergedDoc = SlateCrdtMerger.mergeDocuments(localDoc, remoteDoc)
                                ensureDocImagesDownloaded(
                                    doc = mergedDoc,
                                    remoteImageFiles = remoteImageFiles,
                                    uploadedImages = uploadedImages,
                                    email = activeEmail
                                )
                                ensureDocImagesUploaded(
                                    doc = mergedDoc,
                                    uploadedImages = uploadedImages,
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
                                        signedInEmail = activeEmail,
                                        parentFolderId = folderId
                                    )
                                } else {
                                    remoteFile
                                }
                                val uploadedThumb = uploadThumbnailIfExists(
                                    slateId = slateId,
                                    existingThumbId = remoteThumb?.id ?: prevRecord?.thumbDriveFileId,
                                    email = activeEmail,
                                    folderId = folderId
                                )
                                updatedRecords[slateId] = SyncMetadataStore.SlateSyncRecord(
                                    slateId = slateId,
                                    driveFileId = uploadedMerged.id,
                                    thumbDriveFileId = uploadedThumb?.id ?: remoteThumb?.id,
                                    lastSyncedLocalVersion = mergedDoc.version,
                                    lastSyncedRemoteModifiedMs = uploadedMerged.modifiedTimeMs,
                                    dirtyOffline = false
                                )
                            }
                        }
                    }
                } else if (localDoc == null && remoteFile == null) {
                    updatedRecords.remove(slateId)
                }
            }

            // Re-read latest dirty flags before committing so concurrent edits during upload stay dirty
            val latestDiskState = metaStore.readState()
            for ((id, latestRec) in latestDiskState.records) {
                val syncedRec = updatedRecords[id]
                if (latestRec.dirtyOffline) {
                    val curDoc = repository.loadSlate(id)
                    if (syncedRec == null) {
                        updatedRecords[id] = latestRec
                        followUpSyncRequested.set(true)
                    } else if (curDoc != null && curDoc.version > syncedRec.lastSyncedLocalVersion) {
                        updatedRecords[id] = syncedRec.copy(dirtyOffline = true)
                        followUpSyncRequested.set(true)
                    }
                }
            }

            val now = System.currentTimeMillis()
            metaStore.updateState {
                it.copy(
                    slateFolderId = folderId,
                    tombstoneFileId = tombstoneFileId,
                    records = updatedRecords,
                    uploadedImages = uploadedImages,
                    deletedSlates = mergedDeletedSlates,
                    lastSyncedAt = now
                )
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

    private suspend fun ensureDocImagesUploaded(
        doc: SlateDocument,
        uploadedImages: MutableMap<String, String>,
        email: String,
        folderId: String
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
        email: String
    ) {
        for (img in doc.images) {
            val localFile = repository.getImageFile(img.fileName)
            if (localFile.exists() && localFile.length() > 0L) continue
            val remoteId = remoteImageFiles[img.fileName]?.id ?: uploadedImages[img.fileName]
            if (!remoteId.isNullOrBlank()) {
                try {
                    val bytes = restClient.downloadFileBytes(remoteId, email)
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
        email: String,
        folderId: String
    ): DriveRestClient.RemoteDriveFile? {
        val thumbFile = repository.getThumbnailFile(slateId)
        if (!thumbFile.exists() || thumbFile.length() == 0L) return null
        return try {
            restClient.uploadLocalFile(
                localFile = thumbFile,
                remoteName = SlateRepository.thumbDriveFileName(slateId),
                mimeType = PNG_MIME,
                existingFileId = existingThumbId,
                signedInEmail = email,
                parentFolderId = folderId
            )
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadTombstoneMap(
        fileId: String,
        email: String
    ): Map<String, Long> {
        return try {
            val bytes = restClient.downloadFileBytes(fileId, email)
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
        email: String,
        folderId: String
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
                val msg = "Tap Sync now to grant Google Drive access"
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
