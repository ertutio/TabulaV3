package com.tabula.v3.data.repository

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import com.tabula.v3.data.cache.ImageHashCache
import com.tabula.v3.data.cache.toHashKey
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.model.mediaItemKeyFromUri
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.CleanupAcknowledgementWriteException
import com.tabula.v3.permission.MediaPermissionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

// DATE_MODIFIED can move an existing photo into another month. Retain the original
// order, but never let a different physical row or version inherit its position.
internal fun ImageFile.sameCleanupMemberAs(other: ImageFile): Boolean {
    val version = cleanupMemberVersion() ?: return false
    return version == other.cleanupMemberVersion()
}

private fun ImageFile.cleanupMemberVersion(): String? {
    val key = mediaItemKeyFromUri(uri) ?: return null
    if (uri.scheme != "content" || key.volumeName != volumeName || key.id != id ||
        key.volumeName.equals("internal", true) || ':' in key.volumeName || id <= 0 ||
        size <= 0 || displayName.isBlank() || displayName == "unknown"
    ) return null
    // Unknown dateAdded/path values can only match other unknown values.
    val path = relativePath.orEmpty()
    return "${mediaIdentityKey()}|$dateAdded|$size|$width|$height|" +
        "${path.length}:$path${displayName.length}:$displayName"
}

internal fun ImageFile.cleanupMemberProof(): String? {
    val source = cleanupMemberVersion() ?: return null
    return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(source.toByteArray()), Base64.NO_WRAP)
}

/**
 * 图集清理批次
 * 
 * @param images 本批次的图片列表（可能包含多个小组合并）
 * @param groupIds 包含的组ID列表
 * @param groupBoundaries 组边界索引列表，例如 [0, 3, 8] 表示第一组是 0-2，第二组是 3-7
 */
data class AlbumCleanupBatch(
    val images: List<ImageFile>,
    val groupIds: List<String>,
    val groupBoundaries: List<Int>
) {
    /** 包含的组数量 */
    val groupCount: Int get() = groupIds.size
    
    /** 总图片数量 */
    val imageCount: Int get() = images.size
    
    /**
     * 获取指定索引对应的组ID
     */
    fun getGroupIdForIndex(index: Int): String? {
        // 索引越界检查
        if (index < 0 || index >= images.size) return null
        
        for (i in groupBoundaries.indices) {
            val start = groupBoundaries[i]
            val end = if (i + 1 < groupBoundaries.size) {
                groupBoundaries[i + 1]
            } else {
                images.size
            }
            // 确保 end 不超过 images.size
            val validEnd = end.coerceAtMost(images.size)
            if (index in start until validEnd) {
                return groupIds.getOrNull(i)
            }
        }
        return null
    }
    
    /**
     * 检查索引是否是组的最后一张
     */
    fun isLastInGroup(index: Int): Boolean {
        for (i in groupBoundaries.indices) {
            val end = if (i + 1 < groupBoundaries.size) groupBoundaries[i + 1] else images.size
            if (index == end - 1) {
                return true
            }
        }
        return false
    }
}

/**
 * 图集清理信息
 * 
 * 用于 UI 显示图集清理状态
 */
data class AlbumCleanupInfo(
    val album: Album,
    val state: AlbumCleanupEngine.State,
    val analysisProgress: Float,  // 0-1
    val totalGroups: Int,
    val processedGroups: Int,
    val isCompleted: Boolean
) {
    val remainingGroups: Int get() = (totalGroups - processedGroups).coerceAtLeast(0)
}

/**
 * 图集清理引擎
 * 
 * 负责图集的相似组分析、批次获取和进度管理。
 * 
 * 核心功能：
 * 1. 分析图集内图片的相似组
 * 2. 小组合并逻辑（≤10张的组接续显示）
 * 3. 进度追踪（分析进度、清理进度）
 * 4. 冷却机制（复用相似推荐的冷却逻辑）
 */
class AlbumCleanupEngine(
    private val context: Context
) {
    /**
     * 清理引擎状态
     */
    enum class State {
        IDLE,       // 空闲（未选择图集）
        ANALYZING,  // 正在分析图集
        READY,      // 分析完成，准备清理
        CLEANING,   // 清理中
        COMPLETED   // 已完成
    }
    
    companion object {
        private const val TAG = "AlbumCleanupEngine"
        
        /** 小组合并阈值：单组≤此值时，会与下一组合并显示 */
        const val SMALL_GROUP_THRESHOLD = 10
        
        /** 单批次最大图片数（避免内存过大） */
        const val MAX_BATCH_SIZE = 30
        
        @Volatile
        private var instance: AlbumCleanupEngine? = null
        
        fun getInstance(context: Context): AlbumCleanupEngine {
            return instance ?: synchronized(this) {
                instance ?: AlbumCleanupEngine(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
    
    private val preferences = AppPreferences.getInstance(context)
    private val hashCache = ImageHashCache.getInstance(context)
    private val similarGroupDetector = SimilarGroupDetector(context, hashCache)
    
    // 当前状态
    private val sessionLock = Any()
    private var currentState: State = State.IDLE
    private var currentAlbumId: String? = null
    private var targetGeneration = 0L
    
    private val cacheMutex = Mutex()

    /** 持久组身份与当前可操作行分离；已确认成员缺席不会改变原组 ID。 */
    private data class CleanupGroup(
        val id: String,
        val images: List<ImageFile>,
        val memberKeys: List<String>,
        val original: SimilarGroup?,
        val held: Boolean = false
    )

    /** 在软删除成功后调用；确认事实保留至该图集显式重置。 */
    fun recordUserRemovedImage(image: ImageFile) {
        preferences.acknowledgeCleanupRows(listOf(image))
    }

    // A failed write can leave the in-memory set ahead of disk. Stop before
    // using it to complete a group or discard a checkpoint, and let Deck retry.
    private fun confirmRecycledRows(rows: List<ImageFile>) {
        try {
            preferences.acknowledgeCleanupRows(rows)
        } catch (failure: CleanupAcknowledgementWriteException) {
            throw RecycleBinPersistenceException(failure)
        }
    }
    
    /**
     * 获取当前状态
     */
    fun getState(): State = synchronized(sessionLock) { currentState }
    
    /**
     * 获取当前清理的图集ID
     */
    fun getCurrentAlbumId(): String? = synchronized(sessionLock) { currentAlbumId }

    // Called with sessionLock held. Switching away fences a suspended analysis even if the
    // user later returns to the same album or month before the original work completes.
    private fun activateTarget(albumId: String, newAnalysis: Boolean = false): Long {
        if (currentAlbumId != albumId || newAnalysis) {
            targetGeneration++
            currentAlbumId = albumId
            currentState = if (newAnalysis) State.ANALYZING else State.IDLE
            preferences.currentCleanupAlbumId = albumId
        }
        return targetGeneration
    }
    
    /**
     * 分析图集
     * 
     * 对图集内的图片进行相似组检测，返回分析进度 Flow。
     * 
     * @param album 要分析的图集
     * @param images 图集内的图片列表
     * @return 分析进度 Flow（0-1）
     */
    fun analyzeAlbum(
        album: Album,
        images: List<ImageFile>,
        reset: Boolean = false,
        canCommit: () -> Boolean = { true }
    ): Flow<Float> = flow {
        val generation = synchronized(sessionLock) { activateTarget(album.id, newAnalysis = true) }
        
        emit(0f)
        
        if (images.isEmpty()) {
            // 空图集，直接完成
            android.util.Log.d(TAG, "Album ${album.name} is empty, skipping analysis")
            currentCoroutineContext().ensureActive()
            synchronized(sessionLock) {
                if (generation != targetGeneration) return@flow
                if (!canCommit()) {
                    currentState = State.IDLE
                    return@flow
                }
                currentState = State.COMPLETED
                preferences.saveCleanupDirectory(album.id, emptyMap(), emptyMap(), reset)
            }
            emit(1f)
            return@flow
        }
        
        android.util.Log.d(TAG, "Analyzing album ${album.name} with ${images.size} images")
        
        // 阶段1：预计算哈希（占 70% 进度）
        emit(0.1f)
        similarGroupDetector.ensureHashesComputed(images)
        emit(0.7f)

        // 阶段2：检测相似组（占 25% 进度）
        val similarGroups = withContext(Dispatchers.Default) {
            similarGroupDetector.detectSimilarGroups(images)
        }
        emit(0.85f)

        val allGroups = includeOrphans(similarGroups, images)
        emit(0.9f)
        val proofs = withContext(Dispatchers.Default) {
            images.associate { it.mediaIdentityKey() to it.cleanupMemberProof().orEmpty() }
        }
        currentCoroutineContext().ensureActive()
        synchronized(sessionLock) {
            if (generation != targetGeneration) return@flow
            if (!canCommit()) {
                currentState = State.IDLE
                return@flow
            }
            saveDirectory(album.id, allGroups, proofs, reset)
            currentState = if (allGroups.isEmpty()) State.COMPLETED else State.READY
        }
        emit(1f)
    }

    private fun includeOrphans(similarGroups: List<SimilarGroup>, images: List<ImageFile>): List<SimilarGroup> {
        // 图集清理的核心理念：每张照片都要过一遍，相似的凑在一起显示。
        // C1/T03-HASHVOLUME：成员判定按完整媒体身份键——不同卷同数值 ID
        // 行不因纯 ID 匹配互相吞没。
        val imagesInSimilarGroups = similarGroups.flatMap { it.images }.map { it.toHashKey() }.toSet()
        val orphanImages = images.filter { it.toHashKey() !in imagesInSimilarGroups }
        
        // 为每张孤立图片创建单独的"组"
        val orphanGroups = orphanImages.map { image ->
            SimilarGroup(
                images = listOf(image),
                startTime = image.dateModified,
                endTime = image.dateModified
            )
        }
        
        // 合并相似组和孤立组
        // 排序策略：相似组优先（按大小降序），孤立组按时间排序放后面
        return similarGroups + orphanGroups.sortedBy { it.startTime }
    }

    private fun saveDirectory(albumId: String, allGroups: List<SimilarGroup>, proofs: Map<String, String>, reset: Boolean = false) {
        // 【性能优化】持久化每个组的成员列表，避免重新检测相似组。
        // C1/T03-GROUPID：成员以完整媒体身份键（卷|ID）落盘，恢复按身份解析。
        val groupImageIds = allGroups.associate { group ->
            group.id to group.images.map { it.mediaIdentityKey() }
        }
        preferences.saveCleanupDirectory(albumId, groupImageIds, proofs, reset)
    }
    
    /**
     * 获取图集的总组数
     */
    fun getTotalGroups(albumId: String): Int {
        return preferences.getAlbumTotalGroups(albumId)
    }
    
    /**
     * 获取图集的剩余组数
     */
    fun getRemainingGroups(albumId: String): Int {
        return preferences.getAlbumRemainingGroups(albumId)
    }
    
    /**
     * 获取图集的总照片数（涉及相似组的照片）
     */
    fun getTotalImages(albumId: String): Int {
        return preferences.getAlbumTotalImages(albumId)
    }
    
    /**
     * 获取图集的剩余照片数
     */
    fun getRemainingImages(albumId: String): Int {
        return preferences.getAlbumRemainingImages(albumId)
    }
    
    /**
     * 获取图集的清理进度（已处理组数/总组数）
     */
    fun getCleanupProgress(albumId: String): Float {
        val total = preferences.getAlbumTotalGroups(albumId)
        if (total <= 0) return 0f
        val processed = preferences.getAlbumProcessedGroups(albumId)
        return processed.toFloat() / total
    }
    
    /**
     * 检查图集是否已完成清理
     */
    fun isAlbumCompleted(albumId: String): Boolean {
        return preferences.isAlbumCleanupCompleted(albumId)
    }
    
    /**
     * 获取下一个清理批次
     * 
     * 实现小组合并逻辑：当一组≤10张时，会把下一组的卡片接在后面。
     * 
     * 【性能优化】优先从持久化数据恢复相似组，避免重新检测（O(n²) 操作）
     * 
     * @param albumId 图集ID
     * @param allImages 图集内的所有图片
     * @param excludeGroupIds 需要排除的组ID（用于预加载时排除当前正在处理的组）
     * @param latestSnapshot 最新可访问全池；只用于恢复既有成员，不扩大回退检测范围
     * @param canCommit 当前请求是否仍有权提交；在 IO 线程的会话锁内调用，不得阻塞。
     * @return 清理批次，如果没有更多组则返回 null
     * @throws RecycleBinPersistenceException 回收站读取或专清确认写入失败，可重试。
     */
    suspend fun getNextBatch(
        albumId: String,
        allImages: List<ImageFile>,
        excludeGroupIds: List<String> = emptyList(),
        latestSnapshot: List<ImageFile> = allImages,
        canCommit: () -> Boolean = { true }
    ): AlbumCleanupBatch? = withContext(Dispatchers.IO) {
        val generation = synchronized(sessionLock) {
            // A prefetch belongs to the active batch; it cannot switch cleanup targets.
            if (excludeGroupIds.isNotEmpty() && currentAlbumId != albumId) return@withContext null
            coroutineContext.ensureActive()
            if (!canCommit()) return@withContext null
            activateTarget(albumId)
        }
        fun current(): Boolean {
            coroutineContext.ensureActive()
            return generation == targetGeneration && canCommit()
        }
        
        // 回收记录证明用户已处理；权限快照缺席不证明。保留软删成员身份以恢复
        // 原组 ID，交付时再排除。读取失败须传播，不能当成空回收站继续。
        val recycledRows = RecycleBinManager.getInstance(context).loadRecycleBin()
        val recoveryRows = (recycledRows + latestSnapshot).associateBy { it.mediaIdentityKey() }.values.toList()
        // 每次从完整持久目录恢复，不能将 PARTIAL 子集作为后续 FULL 的缓存基准。
        val groups = resolveGroups(albumId, allImages, recoveryRows, ::current) ?: return@withContext null
        
        // 获取已永久处理的组ID（图集清理模式使用永久标记）
        // C1/T03-GROUPID：先迁移旧口径永久标记（唯一映射→新身份 ID，
        // 歧义/失配原样保留），再读取标记集合。
        synchronized(sessionLock) {
            if (!current()) return@withContext null
            migrateLegacyProcessedGroupIds(albumId, groups.mapNotNull { it.original })
            // 确认持久化后即使清空回收站也可恢复同一个原组。
            if (!current()) return@withContext null
            confirmRecycledRows(recycledRows)
        }
        val acknowledgedKeys = preferences.getAlbumAcknowledgedCleanupMembers(albumId)
        val fullyRecycledGroupIds = groups.filter { group ->
            !group.held && group.memberKeys.isNotEmpty() && group.memberKeys.all { it in acknowledgedKeys }
        }.map { it.id }
        if (fullyRecycledGroupIds.isNotEmpty()) {
            synchronized(sessionLock) {
                if (!current()) return@withContext null
                preferences.markAlbumGroupsPermanentlyProcessed(albumId, fullyRecycledGroupIds)
            }
        }
        val permanentlyProcessedIds = preferences.getAlbumPermanentlyProcessedGroups(albumId)

        // 过滤出未处理的组（同时排除指定的组ID）
        val allExcludeIds = permanentlyProcessedIds + excludeGroupIds.toSet()
        val availableGroups = groups.filter { !it.held && it.id !in allExcludeIds }

        if (availableGroups.isEmpty()) {
            // 空集合也可能由权限持有或预取排除造成；只按完整目录确认完成。
            val directoryIds = preferences.getAlbumGroupIds(albumId)
                .ifEmpty { groups.map { it.id }.toSet() }
            if (groups.none { it.held } && directoryIds.isNotEmpty() && directoryIds.all { it in permanentlyProcessedIds }) {
                synchronized(sessionLock) {
                    if (!current()) return@withContext null
                    currentState = State.COMPLETED
                    preferences.markAlbumCleanupCompleted(albumId)
                }
            }
            return@withContext null
        }

        // C4/T07 P2：批次行按调用方传入的最新快照校验——旧目录的行对象
        // 来自分析/恢复时刻，后续取批与重新预取会把外部删除的行、外部编辑的
        // 陈旧对象带进新批次。完整媒体身份口径：存活行替换为快照最新
        // ImageFile；整组当前不可操作的组**持有**（跳过交付、不标记完成）——
        // 快照缺席区分不了"外部永久删除"与"权限收窄后暂时不可见"（任务 A），
        // 永久完成只能来自用户实际处理（markGroupsProcessed 调用方）；访问
        // 恢复后这些组按最新快照照常交付。组对象保持原样（id 为成员身份键
        // 摘要，剪枝后 copy 会漂移完成标记对账），剪枝只作用于交付的批次行。
        val snapshotByKey = latestSnapshot.associateBy { it.mediaIdentityKey() }
        val operableGroups = availableGroups.mapNotNull { group ->
            val syncedRows = group.images.mapNotNull { snapshotByKey[it.mediaIdentityKey()] }
            // 任何未处理成员缺席都持有整组，不能交付子集后按原 ID 整组完成。
            if (group.memberKeys.any { it !in snapshotByKey && it !in acknowledgedKeys }) {
                null
            } else {
                group to syncedRows.filterNot { it.mediaIdentityKey() in acknowledgedKeys }
            }
        }
        if (operableGroups.isEmpty()) {
            // 全部剩余组当前不可操作（持有）：不置 COMPLETED、不清进度、
            // 不重分析——返回 null 表示"当前无可交付"，未处理意图保留
            return@withContext null
        }

        // 构建批次（小组合并逻辑）
        val batchImages = mutableListOf<ImageFile>()
        val batchGroupIds = mutableListOf<String>()
        val batchBoundaries = mutableListOf<Int>()

        var currentSize = 0
        for ((group, groupRows) in operableGroups) {
            // 检查是否超过最大批次大小
            if (currentSize > 0 && currentSize + groupRows.size > MAX_BATCH_SIZE) {
                break
            }

            // 记录边界
            batchBoundaries.add(currentSize)
            batchGroupIds.add(group.id)
            batchImages.addAll(groupRows)
            currentSize += groupRows.size

            // 如果当前组超过阈值，不再合并
            if (groupRows.size > SMALL_GROUP_THRESHOLD) {
                break
            }

            // 如果总大小已经超过阈值，不再合并
            if (currentSize > SMALL_GROUP_THRESHOLD) {
                break
            }
        }
        
        synchronized(sessionLock) {
            if (!current()) return@withContext null
            currentState = State.CLEANING
        }
        android.util.Log.d(TAG, "Created batch: ${batchImages.size} images, ${batchGroupIds.size} groups")
        
        AlbumCleanupBatch(
            images = batchImages,
            groupIds = batchGroupIds,
            groupBoundaries = batchBoundaries
        )
    }
    
    /**
     * 标记组已处理（永久标记，不会过期）
     * 
     * @param groupId 组ID
     */
    fun markGroupProcessed(groupId: String) {
        markGroupsProcessed(listOf(groupId))
    }
    
    /**
     * 批量标记组已处理（永久标记，不会过期）
     * 
     * @param groupIds 组ID列表
     */
    fun markGroupsProcessed(groupIds: List<String>) {
        getCurrentAlbumId()?.let { markGroupsProcessed(it, groupIds) }
    }

    fun markGroupsProcessed(albumId: String, groupIds: List<String>) {
        if (groupIds.isEmpty()) return
        synchronized(sessionLock) {
            preferences.markAlbumGroupsPermanentlyProcessed(albumId, groupIds)
            android.util.Log.d(TAG, "Permanently marked ${groupIds.size} groups as processed for album $albumId")
            if (preferences.isAlbumCleanupCompleted(albumId)) {
                if (currentAlbumId == albumId) currentState = State.COMPLETED
                preferences.markAlbumCleanupCompleted(albumId)
                android.util.Log.d(TAG, "Album $albumId cleanup completed")
            }
        }
    }
    
    /**
     * 退出图集清理模式
     */
    fun exitCleanupMode() {
        synchronized(sessionLock) {
            targetGeneration++
            currentState = State.IDLE
            currentAlbumId = null
            preferences.currentCleanupAlbumId = null
        }
    }
    
    /**
     * 从持久化数据恢复相似组
     * 
     * 【性能优化】避免重新执行 O(n²) 的相似组检测算法
     * 
     * @param albumId 图集ID
     * @param allImages 图集内的所有图片
     * @return 恢复的相似组列表，如果无法恢复返回 null
     */
    /**
     * C1/T03-GROUPID：旧口径组 ID（"startTime_首张数字 ID"）到当前身份组的
     * 唯一映射迁移。旧 ID 在当前组集合中能唯一映射（组的最早成员数字 ID 与
     * startTime 均匹配）时，**全部**以其为主键的持久化记录一致改写为新身份
     * ID——永久处理标记、组目录、组成员、组数量与 checkpoint 引用；命中多个
     * 候选组（跨卷同数值 ID）或无候选（成员已变化）时**原样保留**歧义记录，
     * 不猜测、不清空用户标记（待解析边界：用户重新处理该组时会写入新格式
     * 标记）。幂等：迁移后旧格式条目被移除，重复调用无进一步变化。
     */
    private fun migrateLegacyProcessedGroupIds(albumId: String, groups: List<SimilarGroup>) {
        // C1/T03-GROUPID 复验轮二：迁移必须覆盖**全部**以组 ID 为主键的持久化
        // 记录（processed_ / groups_ / group_images_ / group_size_ / checkpoint
        // 引用）——只改 processed_ 会使组目录与标记口径分裂：已处理数 1→0、
        // 剩余数失真、完成状态错误。唯一可解析的旧 ID 全部一致改写；歧义/
        // 失配条目原样保留（不猜选、不清空用户标记）。幂等：改写后旧键消失。
        fun uniqueTarget(legacyId: String): SimilarGroup? {
            val (start, firstId) = parseLegacyGroupId(legacyId) ?: return null
            val candidates = groups.filter { group ->
                group.startTime == start && group.images.firstOrNull()?.id == firstId
            }
            return candidates.singleOrNull()
        }

        var changed = false

        // 1) 永久处理标记
        val processed = preferences.getAlbumPermanentlyProcessedGroups(albumId)
        val legacyProcessed = processed.filter { isLegacyGroupId(it) }
        if (legacyProcessed.isNotEmpty()) {
            val migrated = processed.toMutableSet()
            for (legacyId in legacyProcessed) {
                val target = uniqueTarget(legacyId)
                if (target != null) {
                    migrated.remove(legacyId)
                    migrated.add(target.id)
                    changed = true
                    android.util.Log.d(TAG, "Migrated legacy processed marker $legacyId -> ${target.id}")
                }
                // 多候选（跨卷歧义）或无候选（成员已变化）：保留原样。
            }
            if (changed) {
                preferences.replaceAlbumPermanentlyProcessedGroups(albumId, migrated)
            }
        }

        // 2) 组目录 / 成员 / 数量 / checkpoint 引用
        val groupIds = preferences.getAlbumGroupIds(albumId)
        val legacyInGroups = groupIds.filter { isLegacyGroupId(it) }
        val mappings = legacyInGroups.mapNotNull { legacyId ->
            uniqueTarget(legacyId)?.let { legacyId to it }
        }
        if (mappings.isNotEmpty()) {
            // 复审顺序要求：**先改名成员/数量、最后改写组目录**——groups_ 中的
            // 旧 ID 条目保留到最后才消失，充当进程死后自愈的迁移触发器
            // （若先改组目录，崩溃窗口内成员/数量将永久滞留旧键，只能靠
            // 重新分析自愈）。rename 对缺失源键为无操作，重复执行安全。
            mappings.forEach { (legacyId, target) ->
                preferences.renameGroupMembersKey(albumId, legacyId, target.id)
                preferences.renameGroupSizeKey(albumId, legacyId, target.id)
                // 成员值同步改写为完整身份键（与组目录/标记一致身份）：
                // 旧裸数字 ID 按目标组成员对应；已不存在（无法对应）的成员
                // 保留原字符串，由恢复端按既有缺失语义丢弃。
                val members = preferences.getGroupImageIds(albumId, target.id)
                if (!members.isNullOrEmpty()) {
                    val rewritten = members.map { member ->
                        val memberId = member.toLongOrNull()
                        if (memberId != null) {
                            target.images.find { it.id == memberId }?.mediaIdentityKey() ?: member
                        } else {
                            member
                        }
                    }
                    preferences.saveGroupsImageIds(albumId, mapOf(target.id to rewritten))
                }
                android.util.Log.d(TAG, "Migrated legacy group keys $legacyId -> ${target.id}")
            }
            // checkpoint 中的引用同步改写（保序保 index；重复条目按原样逐条
            // 映射）。**保留原保存时刻**——刷新 checkpoint_time_ 会使
            // "分析晚于断点"的时序判据在迁移入口失效（复审 CONCERN 闭环）。
            val checkpoint = preferences.getAlbumCleanupCheckpoint(albumId)
            if (checkpoint != null) {
                val (order, index) = checkpoint
                if (order.any { it in mappings.map { m -> m.first } }) {
                    val mapping = mappings.toMap()
                    val newOrder = order.map { mapping[it]?.id ?: it }
                    preferences.replaceAlbumCleanupCheckpoint(
                        albumId,
                        newOrder,
                        index,
                        preferences.getAlbumCleanupCheckpointSavedAt(albumId)
                    )
                }
            }
            // 组目录最后改写（迁移完成标志；崩溃后旧条目仍在→下次入口续跑自愈）。
            val newGroupIds = groupIds.toMutableSet()
            mappings.forEach { (legacyId, target) ->
                newGroupIds.remove(legacyId)
                newGroupIds.add(target.id)
            }
            preferences.replaceAlbumGroupIds(albumId, newGroupIds)
            changed = true
        }
        if (changed) {
            android.util.Log.d(TAG, "Legacy group identity migration complete for $albumId")
        }
    }

    private suspend fun resolveGroups(
        albumId: String,
        targetRows: List<ImageFile>,
        recoveryRows: List<ImageFile>,
        // Includes the session generation and, for resume, the original checkpoint.
        // Only invoke while holding sessionLock.
        current: () -> Boolean
    ): List<CleanupGroup>? = cacheMutex.withLock {
        val known = preferences.cleanupMemberProofs(albumId)
        // Avoid hashing an entire gallery under the owner lock for a small target.
        val proofs = recoveryRows.asSequence().filter { it.mediaIdentityKey() in known }
            .associate { it.mediaIdentityKey() to it.cleanupMemberProof() }
        currentCoroutineContext().ensureActive()
        val directory = synchronized(sessionLock) {
            if (!current()) return@withLock null
            val existing = preferences.getAlbumGroupIds(albumId)
            val restored = restoreGroupsFromPrefs(albumId, recoveryRows, known, proofs, current)
            if (!current()) return@withLock null
            if (restored != null) {
                // An absent member list invalidates the directory, not the user's progress.
                val held = if (restored.isEmpty()) existing else
                    restored.filter { it.held }.mapTo(mutableSetOf()) { it.id }
                preferences.setHeldCleanupGroups(albumId, held)
                return@withLock restored.takeIf { it.isNotEmpty() }
            }
            if (targetRows.isEmpty() || !canRedetect(albumId, existing, targetRows, recoveryRows)) {
                if (!current()) return@withLock null
                preferences.setHeldCleanupGroups(albumId, existing)
                return@withLock null
            }
            existing
        }
        val groups = includeOrphans(similarGroupDetector.detectSimilarGroups(targetRows), targetRows)
        val versions = targetRows.associate { it.mediaIdentityKey() to (it.cleanupMemberProof() ?: return@withLock null) }
        currentCoroutineContext().ensureActive()
        synchronized(sessionLock) {
            if (!current() || preferences.getAlbumGroupIds(albumId) != directory ||
                !canRedetect(albumId, directory, targetRows, recoveryRows)
            ) return@withLock null
            // Without a durable modern catalog, completion of a re-detected group would
            // be counted against the old aliases and disappear on the next load.
            if (!current()) return@withLock null
            saveDirectory(albumId, groups, versions)
            preferences.setHeldCleanupGroups(albumId, emptySet())
        }
        groups.map { group -> CleanupGroup(group.id, group.images, group.images.map { it.mediaIdentityKey() }, null) }
    }

    private fun partialAccess(): Boolean = MediaPermissionPolicy.mediaAccessLevel(Build.VERSION.SDK_INT) {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    } == MediaPermissionPolicy.MediaAccessLevel.PARTIAL

    // Only called for an uninitialized target or an all-legacy catalog with a visible
    // cross-volume collision. Never guess which volume owns an actionable checkpoint.
    private fun canRedetect(
        albumId: String, directory: Set<String>, targetRows: List<ImageFile>, recoveryRows: List<ImageFile>
    ): Boolean {
        if (partialAccess() || preferences.cleanupMemberProofs(albumId).isNotEmpty() ||
            preferences.getAlbumPermanentlyProcessedGroups(albumId).isNotEmpty() ||
            preferences.getAlbumAcknowledgedCleanupMembers(albumId).isNotEmpty()
        ) return false
        val saved = getCheckpoint(albumId)?.first
        if (directory.isEmpty()) return saved == null && preferences.getAlbumTotalGroups(albumId) < 0
        // Historic collisions can repeat one ambiguous alias in a checkpoint, an
        // invalid position which has no unique group to resume. Never reuse its index.
        if (saved != null && (saved.size <= 1 || saved.toSet() != directory || directory.size != 1)) return false
        val byId = recoveryRows.groupBy { it.id }
        val targets = targetRows.associateBy { it.mediaIdentityKey() }
        return directory.all { alias ->
            preferences.getGroupImageIds(albumId, alias).orEmpty().all { bare ->
                val candidates = byId[bare.toLongOrNull()] ?: return false
                candidates.all { targets[it.mediaIdentityKey()] == it }
            }
        }
    }

    private fun restoreGroupsFromPrefs(
        albumId: String, allImages: List<ImageFile>,
        known: Map<String, String>, proofs: Map<String, String?>, current: () -> Boolean
    ): List<CleanupGroup>? {
        val groupIds = preferences.getAlbumGroupIds(albumId)
        val total = preferences.getAlbumTotalGroups(albumId)
        if (groupIds.isEmpty() && total < 0) return null
        if (groupIds.size != total || groupIds.isEmpty()) return emptyList()
        val members = groupIds.associateWith { groupId ->
            val keys = preferences.getGroupImageIds(albumId, groupId)
            val count = preferences.getGroupImageCount(albumId, groupId)
            if (keys.isNullOrEmpty() || count > 0 && keys.size != count) return emptyList()
            keys
        }

        // Verify modern member keys exactly. Legacy timestamps cannot disambiguate
        // volumes, even if a later restricted snapshot exposes just one candidate.
        val imageMap = allImages.associateBy { it.mediaIdentityKey() }
        val imagesById = allImages.groupBy { it.id }
        val legacyGroups = groupIds.filter(::isLegacyGroupId)
        val collisions = legacyGroups.filterTo(mutableSetOf()) { groupId ->
            members.getValue(groupId).any { key ->
                key.toLongOrNull()?.let { imagesById[it].orEmpty().size > 1 } == true
            }
        }
        if (!current()) return null
        val ambiguous = preferences.rememberAmbiguousCleanupGroups(albumId, collisions)
        val restricted = legacyGroups.isNotEmpty() && partialAccess()
        // Retain full re-detection for genuinely ambiguous old layouts. Its results
        // have no legacy aliases and cannot inherit an old index or permanent marker.
        if (collisions.isNotEmpty() && legacyGroups.size == groupIds.size) return null

        val restoredGroups = mutableListOf<CleanupGroup>()
        val upgrades = mutableMapOf<String, List<String>>()
        val newProofs = mutableMapOf<String, String>()

        for (groupId in groupIds) {
            val memberKeys = members.getValue(groupId)

            // 成员目录是完整组，快照只是本次可见行。缺席时持有整组，不能
            // 将子集重建成另一个组 ID，也不能丢掉目录后触发局部重新检测。
            val groupImages = mutableListOf<ImageFile>()
            val resolvedKeys = mutableListOf<String>()
            val legacy = isLegacyGroupId(groupId)
            for (key in memberKeys) {
                val exact = imageMap[key]
                if (exact != null) {
                    groupImages.add(exact)
                    resolvedKeys.add(exact.mediaIdentityKey())
                    continue
                }
                if (key.toLongOrNull() == null) {
                    resolvedKeys.add(key)
                    continue
                }
                // 旧格式裸 ID：唯一才解析；跨卷歧义不得猜测。
                val unique = imagesById[key.toLongOrNull()]?.singleOrNull()
                if (unique != null) groupImages.add(unique)
                resolvedKeys.add(unique?.mediaIdentityKey() ?: key)
            }

            val complete = groupImages.size == memberKeys.size
            val bare = memberKeys.any { it.toLongOrNull() != null }
            val original = if (complete && legacy) {
                SimilarGroup(
                    // 保留持久成员顺序：外部编辑不应移动旧断点指向的身份。
                    images = groupImages,
                    startTime = groupImages.minOf { it.dateModified },
                    endTime = groupImages.maxOf { it.dateModified }
                )
            } else null
            // A unique numeric ID in a restricted snapshot does not prove its volume.
            // Modern groups bind the full member set. A raw legacy alias only supports
            // the original primary-volume layout and the original first ID and time.
            var held = when {
                legacy -> original == null || groupId in ambiguous ||
                    groupId != "${original.startTime}_${original.images.first().id}" ||
                    (bare && (restricted || groupImages.any { it.volumeName != "external_primary" }))
                bare -> !complete || similarGroupId(groupImages) != groupId
                else -> false
            }
            val additions = mutableMapOf<String, String>()
            for (row in groupImages) {
                val key = row.mediaIdentityKey()
                if (key in known) {
                    if (proofs[key] != known[key]) held = true
                } else {
                    val proof = row.cleanupMemberProof()
                    if (proof == null) held = true else additions[key] = proof
                }
            }
            if (!held) {
                newProofs.putAll(additions)
                if (bare && !legacy) upgrades[groupId] = resolvedKeys
            }
            restoredGroups.add(
                CleanupGroup(
                    id = if (!held && original != null) original.id else groupId,
                    images = groupImages,
                    memberKeys = resolvedKeys,
                    original = original.takeUnless { held },
                    held = held
                )
            )
        }

        if (!current()) return null
        preferences.addCleanupMemberProofs(albumId, newProofs)
        if (upgrades.isNotEmpty()) preferences.saveGroupsImageIds(albumId, upgrades)
        // 有效目录但没有完整可见组是持有，不是“没有持久数据”。
        // 按组大小降序排列（与原始检测结果一致）
        return restoredGroups.sortedByDescending { it.memberKeys.size }
    }
    
    // ==================== 断点续传 ====================
    
    /**
     * 保存清理断点
     * 
     * @param groupIds 当前批次的组ID列表
     * @param currentIndex 当前在批次中的索引位置
     */
    fun saveCheckpoint(groupIds: List<String>, currentIndex: Int) {
        getCurrentAlbumId()?.let { saveCheckpoint(it, groupIds, currentIndex) }
    }

    fun saveCheckpoint(albumId: String, groupIds: List<String>, currentIndex: Int) {
        synchronized(sessionLock) {
            preferences.saveAlbumCleanupCheckpoint(albumId, groupIds, currentIndex)
            android.util.Log.d(TAG, "Saved checkpoint for album $albumId: index=$currentIndex, groups=${groupIds.size}")
        }
    }
    
    /**
     * 获取清理断点
     * 
     * @param albumId 图集ID
     * @return 断点信息 (组ID列表, 当前索引)，如果没有断点返回 null
     */
    fun getCheckpoint(albumId: String): Pair<List<String>, Int>? {
        return preferences.getAlbumCleanupCheckpoint(albumId)
    }
    
    /**
     * 清除清理断点
     * 
     * @param albumId 图集ID
     */
    fun clearCheckpoint(albumId: String) {
        synchronized(sessionLock) {
            preferences.clearAlbumCleanupCheckpoint(albumId)
            android.util.Log.d(TAG, "Cleared checkpoint for album $albumId")
        }
    }
    
    /**
     * 从断点恢复批次
     * 
     * 根据保存的组ID列表重建批次数据
     * 
     * @param albumId 图集ID
     * @param allImages 图集内的所有图片
     * @param latestSnapshot 最新可访问全池；跨月编辑不改变持久成员身份
     * @param canCommit 当前请求是否仍有权提交；在 IO 线程的会话锁内调用，不得阻塞。
     * @return 恢复的批次和起始索引，如果无法恢复返回 null
     * @throws RecycleBinPersistenceException 回收站读取或专清确认写入失败，可重试。
     */
    suspend fun getCheckpointBatch(
        albumId: String,
        allImages: List<ImageFile>,
        latestSnapshot: List<ImageFile> = allImages,
        canCommit: () -> Boolean = { true }
    ): Pair<AlbumCleanupBatch, Int>? = withContext(Dispatchers.IO) {
        val (generation, checkpoint, savedAt) = synchronized(sessionLock) {
            coroutineContext.ensureActive()
            if (!canCommit()) return@withContext null
            Triple(
                targetGeneration,
                getCheckpoint(albumId) ?: return@withContext null,
                preferences.getAlbumCleanupCheckpointSavedAt(albumId)
            )
        }
        val (savedGroupIds, savedIndex) = checkpoint
        fun checkpointIsCurrent(expected: Pair<List<String>, Int>?): Boolean {
            coroutineContext.ensureActive()
            // Reading an expired checkpoint also clears it. Test ownership first.
            return generation == targetGeneration && canCommit() &&
                preferences.getAlbumCleanupCheckpointSavedAt(albumId) == savedAt && getCheckpoint(albumId) == expected
        }
        
        val recycledRows = RecycleBinManager.getInstance(context).loadRecycleBin()
        val recoveryRows = (recycledRows + latestSnapshot).associateBy { it.mediaIdentityKey() }.values.toList()
        val groups = resolveGroups(albumId, allImages, recoveryRows) {
            checkpointIsCurrent(checkpoint)
        } ?: return@withContext null
        
        if (groups.isEmpty()) return@withContext null

        // C1/T03-GROUPID：与 getNextBatch 同口径——先迁移旧口径持久化身份
        // （唯一映射→新身份 ID，歧义原样保留），升级窗口内断点记录的旧 ID
        // 才不会漏掉已迁移的标记与组目录。
        val migratedCheckpoint = synchronized(sessionLock) {
            if (!checkpointIsCurrent(checkpoint)) return@withContext null
            migrateLegacyProcessedGroupIds(albumId, groups.mapNotNull { it.original })
            coroutineContext.ensureActive()
            if (!canCommit()) return@withContext null
            confirmRecycledRows(recycledRows)
            getCheckpoint(albumId)
        }

        fun clearRestoredCheckpoint() = synchronized(sessionLock) {
            if (checkpointIsCurrent(migratedCheckpoint)) clearCheckpoint(albumId)
        }
        val acknowledgedKeys = preferences.getAlbumAcknowledgedCleanupMembers(albumId)
        val checkpointSnapshotByKey = latestSnapshot.associateBy { it.mediaIdentityKey() }
        // 获取已永久处理的组ID
        val permanentlyProcessedIds = preferences.getAlbumPermanentlyProcessedGroups(albumId)

        // 根据保存的组ID重建批次。
        // C1/T03-GROUPID 复验轮一：新格式组 ID 精确匹配；旧口径别名仅在
        // **唯一候选**时解析——两卷的不同组共用同一旧别名时，任何 last-wins
        // 猜选都会把旧索引套到错误组上跳过照片。此时明确放弃续接并安全重算
        // （仅清断点，不清除永久处理意图、不自动标记任一候选）。
        val aliasGroups = groups.filter { it.original != null }.groupBy { group ->
            "${group.original!!.startTime}_${group.images.firstOrNull()?.id ?: 0}"
        }
        val hasAmbiguousSavedId = savedGroupIds.any { savedId ->
            groups.none { it.id == savedId } && (aliasGroups[savedId]?.size ?: 0) >= 2
        }
        if (hasAmbiguousSavedId) {
            android.util.Log.w(TAG, "Ambiguous legacy checkpoint ids for $albumId; abandoning resume for safe re-detection")
            clearRestoredCheckpoint()
            return@withContext null
        }
        val groupMap = groups.associateBy { it.id } +
            aliasGroups.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val batchImages = mutableListOf<ImageFile>()
        val batchGroupIds = mutableListOf<String>()
        val batchBoundaries = mutableListOf<Int>()

        for (groupId in savedGroupIds) {
            val group = groupMap[groupId]
            if (group?.held == true) return@withContext null
            val effectiveId = group?.id ?: groupId
            if (group != null && effectiveId !in permanentlyProcessedIds) {
                if (group.memberKeys.any { it !in checkpointSnapshotByKey && it !in acknowledgedKeys }) {
                    // 临时不可见：保留原 ID、顺序和位置，FULL 后同实例可再次恢复。
                    return@withContext null
                }
                if (group.memberKeys.any { it in acknowledgedKeys }) {
                    // 明确删除已缩短可操作成员，旧索引无法判断保存与删除先后。
                    // 安全从该原组剩余行重开，不能盲目平移而漏掉尚未浏览的成员。
                    clearRestoredCheckpoint()
                    return@withContext null
                }
                batchBoundaries.add(batchImages.size)
                batchGroupIds.add(effectiveId)
                batchImages.addAll(group.images)
            }
        }

        // 检查保存的组是否仍有未处理项（如果全部已处理，说明断点无效）
        if (batchImages.isEmpty()) {
            clearRestoredCheckpoint()
            return@withContext null
        }

        // C1/T03-GROUPID 复验轮三（断点位置有效性）：批次组成（组解析结果/
        // 成员集合/处理标记过滤）与保存时不一致——任一保存组未能原样进入
        // 批次（如成员删除使组 ID 变化被丢弃）——旧位置索引指向的图像已
        // 不可信：安全放弃断点，从正常批次入口重新开始（孤立照片经孤儿组
        // 照常进入批次，不遗漏）。仅清断点，不清除永久处理意图、不自动
        // 标记未浏览组。
        if (batchGroupIds.size != savedGroupIds.size) {
            android.util.Log.w(
                TAG,
                "Checkpoint batch composition changed for $albumId " +
                    "(${savedGroupIds.size} -> ${batchGroupIds.size} groups); abandoning stale index"
            )
            clearRestoredCheckpoint()
            return@withContext null
        }
        // 成员集不变但断点保存后分析重跑过（重进入口必先 analyzeAlbum，
        // analyzed_ 晚于断点保存时刻）时，组内按 DATE_MODIFIED 的排序可能
        // 已移动——位置同样不可确认：放弃并安全重开。正常续接（保存后未
        // 重分析）不受影响。
        val analyzedAt = preferences.getAlbumAnalyzedAt(albumId)
        if (savedIndex > 0 && savedAt > 0L && analyzedAt > savedAt) {
            android.util.Log.w(
                TAG,
                "Album re-analyzed after checkpoint save for $albumId; abandoning stale index"
            )
            clearRestoredCheckpoint()
            return@withContext null
        }

        // 行版本取最新快照，顺序取持久成员目录。缺席只持有，不清断点。
        if (batchImages.any { checkpointSnapshotByKey[it.mediaIdentityKey()] == null }) {
            android.util.Log.w(
                TAG,
                "Checkpoint rows missing in fresh snapshot for $albumId; holding resume"
            )
            return@withContext null
        }
        val syncedBatchImages = batchImages.map { checkpointSnapshotByKey[it.mediaIdentityKey()]!! }

        // 确保索引在有效范围内
        val validIndex = savedIndex.coerceIn(0, syncedBatchImages.size - 1)

        synchronized(sessionLock) {
            if (!checkpointIsCurrent(migratedCheckpoint)) return@withContext null
            activateTarget(albumId)
            currentState = State.CLEANING
        }

        android.util.Log.d(TAG, "Restored checkpoint batch: ${syncedBatchImages.size} images, starting at index $validIndex")

        val batch = AlbumCleanupBatch(
            images = syncedBatchImages,
            groupIds = batchGroupIds,
            groupBoundaries = batchBoundaries
        )

        Pair(batch, validIndex)
    }
    
    /**
     * 重置图集清理状态
     * 
     * @param albumId 图集ID
     */
    fun resetAlbumState(albumId: String) {
        synchronized(sessionLock) {
            preferences.resetAlbumCleanupState(albumId)
            if (currentAlbumId == albumId) {
                targetGeneration++
                currentState = State.IDLE
            }
        }
    }
    
    /**
     * 获取图集清理信息（用于 UI 显示）
     * 
     * @param album 图集
     * @return 图集清理信息
     */
    fun getAlbumCleanupInfo(album: Album): AlbumCleanupInfo {
        val totalGroups = preferences.getAlbumTotalGroups(album.id)
        val processedGroups = preferences.getAlbumProcessedGroups(album.id)
        val isCompleted = preferences.isAlbumCleanupCompleted(album.id)
        
        val activeState = synchronized(sessionLock) { currentState.takeIf { currentAlbumId == album.id } }
        val state = when {
            isCompleted -> State.COMPLETED
            activeState != null -> activeState
            totalGroups < 0 -> State.IDLE  // 未分析
            totalGroups == 0 -> State.COMPLETED  // 无相似组
            else -> State.READY
        }
        
        val progress = if (totalGroups > 0) {
            processedGroups.toFloat() / totalGroups
        } else {
            0f
        }
        
        return AlbumCleanupInfo(
            album = album,
            state = state,
            analysisProgress = if (state == State.ANALYZING) 0f else 1f,
            totalGroups = totalGroups.coerceAtLeast(0),
            processedGroups = processedGroups,
            isCompleted = isCompleted
        )
    }
}
