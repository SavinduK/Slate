package com.savindu.slate.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lightweight plain-file JSON persistence (`drive_sync_meta.json`) tracking:
 * - Signed-in Google account (`email`, `displayName`) and scope mode (`useDriveFileScope`)
 * - Separate per-space sync catalogs (`appdata` vs `drive_file`) so switching scopes cleanly tracks
 *   each Drive location's file IDs, remote `modifiedTime`, local `version`, and uploaded image hashes
 * - Offline dirty queue + slate deletion tombstones (`deletedSlates`) + pending Drive trash operations
 */
class SyncMetadataStore(context: Context) {

    private val metaFile = File(context.filesDir, "drive_sync_meta.json")
    private val mutex = Mutex()

    data class SlateSyncRecord(
        val slateId: String,
        val driveFileId: String? = null,
        val thumbDriveFileId: String? = null,
        val lastSyncedLocalVersion: Long = 0L,
        val lastSyncedRemoteModifiedMs: Long = 0L,
        val dirtyOffline: Boolean = false,
        val collaborators: List<String> = emptyList()
    )

    data class SpaceSyncState(
        val slateFolderId: String? = null,
        val tombstoneFileId: String? = null,
        val records: Map<String, SlateSyncRecord> = emptyMap(),
        val uploadedImages: Map<String, String> = emptyMap(), // fileName (img_<hash>.webp) -> driveFileId
        val deletedSlates: Map<String, Long> = emptyMap(),    // slateId -> deletedAtEpochMs
        val pendingTrashFileIds: Set<String> = emptySet()     // Drive file IDs queued for trash while offline
    )

    data class PersistedSyncState(
        val signedInEmail: String? = null,
        val displayName: String? = null,
        val useDriveFileScope: Boolean = false,
        val lastSyncedAt: Long = 0L,
        val appDataSpace: SpaceSyncState = SpaceSyncState(),
        val driveFileSpace: SpaceSyncState = SpaceSyncState()
    ) {
        fun activeSpace(): SpaceSyncState = if (useDriveFileScope) driveFileSpace else appDataSpace

        fun withActiveSpace(updated: SpaceSyncState): PersistedSyncState {
            return if (useDriveFileScope) {
                copy(driveFileSpace = updated)
            } else {
                copy(appDataSpace = updated)
            }
        }
    }

    @Volatile
    private var cachedState: PersistedSyncState? = null

    suspend fun readState(): PersistedSyncState = withContext(Dispatchers.IO) {
        mutex.withLock {
            cachedState?.let { return@withLock it }
            val loaded = readFromDiskUnlocked()
            cachedState = loaded
            loaded
        }
    }

    suspend fun updateState(transform: (PersistedSyncState) -> PersistedSyncState): PersistedSyncState =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = cachedState ?: readFromDiskUnlocked()
                val updated = transform(current)
                cachedState = updated
                writeToDiskUnlocked(updated)
                updated
            }
        }

    suspend fun markSlateDirty(slateId: String) {
        updateState { state ->
            fun markInSpace(space: SpaceSyncState): SpaceSyncState {
                val existing = space.records[slateId] ?: SlateSyncRecord(slateId = slateId)
                val updatedRecords = space.records + (slateId to existing.copy(dirtyOffline = true))
                // If re-created/saved, ensure it is not marked deleted
                val updatedDeleted = space.deletedSlates - slateId
                return space.copy(records = updatedRecords, deletedSlates = updatedDeleted)
            }
            state.copy(
                appDataSpace = markInSpace(state.appDataSpace),
                driveFileSpace = markInSpace(state.driveFileSpace)
            )
        }
    }

    suspend fun recordLocalSlateDeletion(slateId: String, deletedAtMs: Long = System.currentTimeMillis()) {
        updateState { state ->
            fun deleteInSpace(space: SpaceSyncState): SpaceSyncState {
                val rec = space.records[slateId]
                val extraTrash = buildSet {
                    addAll(space.pendingTrashFileIds)
                    rec?.driveFileId?.let { add(it) }
                    rec?.thumbDriveFileId?.let { add(it) }
                }
                return space.copy(
                    records = space.records - slateId,
                    deletedSlates = space.deletedSlates + (slateId to deletedAtMs),
                    pendingTrashFileIds = extraTrash
                )
            }
            state.copy(
                appDataSpace = deleteInSpace(state.appDataSpace),
                driveFileSpace = deleteInSpace(state.driveFileSpace)
            )
        }
    }

    private fun readFromDiskUnlocked(): PersistedSyncState {
        if (!metaFile.exists()) return PersistedSyncState()
        return try {
            val root = JSONObject(metaFile.readText(Charsets.UTF_8))
            PersistedSyncState(
                signedInEmail = root.optString("signedInEmail", "").ifBlank { null },
                displayName = root.optString("displayName", "").ifBlank { null },
                useDriveFileScope = root.optBoolean("useDriveFileScope", false),
                lastSyncedAt = root.optLong("lastSyncedAt", 0L),
                appDataSpace = parseSpace(root.optJSONObject("appDataSpace")),
                driveFileSpace = parseSpace(root.optJSONObject("driveFileSpace"))
            )
        } catch (_: Exception) {
            PersistedSyncState()
        }
    }

    private fun parseSpace(obj: JSONObject?): SpaceSyncState {
        if (obj == null) return SpaceSyncState()
        val recordsObj = obj.optJSONObject("records")
        val records = LinkedHashMap<String, SlateSyncRecord>()
        if (recordsObj != null) {
            val keys = recordsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val r = recordsObj.optJSONObject(k) ?: continue
                val collabsArr = r.optJSONArray("collaborators")
                val collabs = ArrayList<String>()
                if (collabsArr != null) {
                    for (i in 0 until collabsArr.length()) {
                        val email = collabsArr.optString(i, "")
                        if (email.isNotBlank()) collabs.add(email)
                    }
                }
                records[k] = SlateSyncRecord(
                    slateId = k,
                    driveFileId = r.optString("driveFileId", "").ifBlank { null },
                    thumbDriveFileId = r.optString("thumbDriveFileId", "").ifBlank { null },
                    lastSyncedLocalVersion = r.optLong("lastSyncedLocalVersion", 0L),
                    lastSyncedRemoteModifiedMs = r.optLong("lastSyncedRemoteModifiedMs", 0L),
                    dirtyOffline = r.optBoolean("dirtyOffline", false),
                    collaborators = collabs
                )
            }
        }

        val imagesObj = obj.optJSONObject("uploadedImages")
        val images = LinkedHashMap<String, String>()
        if (imagesObj != null) {
            val keys = imagesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = imagesObj.optString(k, "")
                if (v.isNotBlank()) images[k] = v
            }
        }

        val deletedObj = obj.optJSONObject("deletedSlates")
        val deleted = LinkedHashMap<String, Long>()
        if (deletedObj != null) {
            val keys = deletedObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                deleted[k] = deletedObj.optLong(k, 0L)
            }
        }

        val trashArr = obj.optJSONArray("pendingTrashFileIds")
        val trashSet = LinkedHashSet<String>()
        if (trashArr != null) {
            for (i in 0 until trashArr.length()) {
                val id = trashArr.optString(i, "")
                if (id.isNotBlank()) trashSet.add(id)
            }
        }

        return SpaceSyncState(
            slateFolderId = obj.optString("slateFolderId", "").ifBlank { null },
            tombstoneFileId = obj.optString("tombstoneFileId", "").ifBlank { null },
            records = records,
            uploadedImages = images,
            deletedSlates = deleted,
            pendingTrashFileIds = trashSet
        )
    }

    private fun writeToDiskUnlocked(state: PersistedSyncState) {
        try {
            val root = JSONObject().apply {
                put("signedInEmail", state.signedInEmail ?: "")
                put("displayName", state.displayName ?: "")
                put("useDriveFileScope", state.useDriveFileScope)
                put("lastSyncedAt", state.lastSyncedAt)
                put("appDataSpace", serializeSpace(state.appDataSpace))
                put("driveFileSpace", serializeSpace(state.driveFileSpace))
            }
            val tmp = File(metaFile.parentFile, "drive_sync_meta.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            tmp.renameTo(metaFile)
        } catch (_: Exception) {
        }
    }

    private fun serializeSpace(space: SpaceSyncState): JSONObject {
        val recordsObj = JSONObject()
        for ((k, r) in space.records) {
            recordsObj.put(
                k,
                JSONObject().apply {
                    put("driveFileId", r.driveFileId ?: "")
                    put("thumbDriveFileId", r.thumbDriveFileId ?: "")
                    put("lastSyncedLocalVersion", r.lastSyncedLocalVersion)
                    put("lastSyncedRemoteModifiedMs", r.lastSyncedRemoteModifiedMs)
                    put("dirtyOffline", r.dirtyOffline)
                    put("collaborators", JSONArray(r.collaborators))
                }
            )
        }
        val imagesObj = JSONObject()
        for ((k, v) in space.uploadedImages) {
            imagesObj.put(k, v)
        }
        val deletedObj = JSONObject()
        for ((k, v) in space.deletedSlates) {
            deletedObj.put(k, v)
        }
        return JSONObject().apply {
            put("slateFolderId", space.slateFolderId ?: "")
            put("tombstoneFileId", space.tombstoneFileId ?: "")
            put("records", recordsObj)
            put("uploadedImages", imagesObj)
            put("deletedSlates", deletedObj)
            put("pendingTrashFileIds", JSONArray(space.pendingTrashFileIds.toList()))
        }
    }
}
