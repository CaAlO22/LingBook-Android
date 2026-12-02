package com.lingji.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.google.gson.Gson
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.DiaryRevisionDao
import com.lingji.app.data.db.dao.HabitAuditDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.MemoryInsertResult
import com.lingji.app.data.db.dao.ProfileClueDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.DiaryEntity
import com.lingji.app.data.db.entities.DiaryRevisionEntity
import com.lingji.app.data.db.entities.HabitAuditEntity
import com.lingji.app.data.db.entities.HabitEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import com.lingji.app.data.db.entities.SyncTombstoneEntity
import com.lingji.app.data.dream.DiaryEditor
import com.lingji.app.data.dream.HabitMaintenance
import com.lingji.app.data.sync.SyncRepository
import com.lingji.app.domain.dream.DreamHabitAction
import com.lingji.app.domain.dream.HabitStatementRevision
import com.lingji.app.domain.memory.MemoryPolicy
import com.lingji.app.domain.tool.memory.MemoryTools
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val dao: AgentMemoryDao,
    private val diaryDao: DiaryDao,
    private val habitDao: HabitDao,
    private val diaryRevisionDao: DiaryRevisionDao,
    private val habitAuditDao: HabitAuditDao,
    private val profileClueDao: ProfileClueDao,
    private val diaryEditor: DiaryEditor,
    private val habitMaintenance: HabitMaintenance,
    private val database: LingjiDatabase
) : ViewModel() {

    private val gson = Gson()

    private val _memories = MutableStateFlow<List<AgentMemoryEntity>>(emptyList())
    val memories: StateFlow<List<AgentMemoryEntity>> = _memories

    private val _diaries = MutableStateFlow<List<DiaryEntity>>(emptyList())
    val diaries: StateFlow<List<DiaryEntity>> = _diaries

    private val _habits = MutableStateFlow<List<HabitEntity>>(emptyList())
    val habits: StateFlow<List<HabitEntity>> = _habits

    private val _profileClues = MutableStateFlow<List<ProfileClueEntity>>(emptyList())
    val profileClues: StateFlow<List<ProfileClueEntity>> = _profileClues

    private val _diaryRevisions = MutableStateFlow<List<DiaryRevisionEntity>>(emptyList())
    val diaryRevisions: StateFlow<List<DiaryRevisionEntity>> = _diaryRevisions

    private val _habitAudits = MutableStateFlow<List<HabitAuditEntity>>(emptyList())
    val habitAudits: StateFlow<List<HabitAuditEntity>> = _habitAudits

    private val _habitStatementHistory = MutableStateFlow<List<HabitStatementRevision>>(emptyList())
    val habitStatementHistory: StateFlow<List<HabitStatementRevision>> = _habitStatementHistory

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun consumeMessage() {
        _message.value = null
    }

    fun load() {
        viewModelScope.launch {
            _memories.value = dao.getAllOnce()
            _diaries.value = diaryDao.getAllOnce()
            _habits.value = habitDao.getAllOnce()
            _profileClues.value = profileClueDao.getPending()
        }
    }

    fun deleteDiary(id: String) {
        viewModelScope.launch {
            database.withTransaction {
                diaryDao.deleteById(id)
                database.syncTombstoneDao().insertAll(
                    listOf(SyncTombstoneEntity(SyncRepository.TBL_DIARY, id, System.currentTimeMillis()))
                )
            }
            load()
        }
    }

    fun editDiary(id: String, body: String) {
        viewModelScope.launch {
            captureFailure("日记保存失败") { diaryEditor.editBody(id, body) } ?: return@launch
            load()
            loadDiaryRevisions(id)
        }
    }

    fun rollbackDiary(diaryId: String, revisionId: String) {
        viewModelScope.launch {
            captureFailure("日记回滚失败") { diaryEditor.rollback(diaryId, revisionId) } ?: return@launch
            load()
            loadDiaryRevisions(diaryId)
        }
    }

    fun loadDiaryRevisions(diaryId: String) {
        viewModelScope.launch {
            _diaryRevisions.value = diaryRevisionDao.getForDiary(diaryId)
        }
    }

    fun reviseHabit(key: String, statement: String) {
        val text = statement.trim()
        if (text.isEmpty()) {
            _message.value = "习惯表述不能为空"
            return
        }
        viewModelScope.launch {
            val result = captureFailure("习惯修订失败") {
                habitMaintenance.applyUserCorrection(
                    action = DreamHabitAction(
                        action = "revise",
                        key = key,
                        statement = text,
                        trigger = emptyMap(),
                        evidence = emptyList()
                    ),
                    correctionQuote = "用户在记忆管理页直接修订习惯表述"
                )
            } ?: return@launch
            if (result.errors.isNotEmpty()) {
                _message.value = result.errors.first().message
            } else {
                load()
                loadHabitHistory(key)
            }
        }
    }

    fun retireHabit(key: String) {
        viewModelScope.launch {
            val result = captureFailure("习惯退役失败") {
                habitMaintenance.applyUserCorrection(
                    action = DreamHabitAction(
                        action = "retire",
                        key = key,
                        statement = null,
                        trigger = emptyMap(),
                        evidence = emptyList()
                    ),
                    correctionQuote = "用户在记忆管理页直接退役习惯"
                )
            } ?: return@launch
            if (result.errors.isNotEmpty()) {
                _message.value = result.errors.first().message
            } else {
                load()
                loadHabitHistory(key)
            }
        }
    }

    fun loadHabitHistory(key: String) {
        viewModelScope.launch {
            _habitAudits.value = habitAuditDao.getForHabit(key)
            val habit = habitDao.getByKey(key)
            _habitStatementHistory.value = habit?.let { parseStatementHistory(it.statementHistoryJson) }.orEmpty()
        }
    }

    fun confirmProfileClue(clue: ProfileClueEntity) {
        viewModelScope.launch {
            captureFailure("档案线索确认失败") {
                database.withTransaction {
                    val now = System.currentTimeMillis()
                    val inserted = dao.insertWithPolicy(
                        AgentMemoryEntity(
                            id = UUID.randomUUID().toString(),
                            content = clue.content,
                            category = MemoryTools.PROFILE_CATEGORY,
                            createdAt = now,
                            updatedAt = now
                        ),
                        MemoryPolicy.LIMITS
                    )
                    if (inserted is MemoryInsertResult.ProfileFull) {
                        error("档案已满（${MemoryPolicy.PROFILE_LIMIT} 条），请先合并或删除旧条目")
                    }
                    profileClueDao.updateStatus(clue.id, "CONFIRMED", now)
                }
            } ?: return@launch
            load()
        }
    }

    fun ignoreProfileClue(clue: ProfileClueEntity) {
        viewModelScope.launch {
            captureFailure("档案线索忽略失败") {
                profileClueDao.updateStatus(clue.id, "IGNORED", System.currentTimeMillis())
            } ?: return@launch
            load()
        }
    }

    fun save(id: String?, content: String, category: String) {
        val text = content.trim()
        if (text.isEmpty()) {
            _message.value = "内容不能为空"
            return
        }
        if (category !in MemoryTools.CATEGORIES) {
            _message.value = "类别无效"
            return
        }
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (id == null) {
                when (val result = dao.insertWithPolicy(
                    AgentMemoryEntity(UUID.randomUUID().toString(), text, category, now, now),
                    MemoryPolicy.LIMITS
                )) {
                    MemoryInsertResult.ProfileFull -> {
                        _message.value = "档案已满（${MemoryPolicy.PROFILE_LIMIT} 条），请先合并或删除旧条目"
                        return@launch
                    }
                    is MemoryInsertResult.Duplicate -> {
                        _message.value = "这条记忆已存在"
                        return@launch
                    }
                    is MemoryInsertResult.Inserted -> if (result.evicted.isNotEmpty()) {
                        _message.value = "已到类别上限，自动淘汰最旧的 ${result.evicted.size} 条记忆"
                    }
                }
            } else {
                dao.update(id, text, category, now)
                if (category != MemoryPolicy.PROFILE) {
                    MemoryPolicy.LIMITS[category]?.let { dao.trimToLimit(category, it) }
                }
            }
            load()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            dao.deleteById(id)
            load()
        }
    }

    private suspend fun <T> captureFailure(fallback: String, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        _message.value = error.message ?: fallback
        null
    }

    private fun parseStatementHistory(json: String?): List<HabitStatementRevision> = runCatching {
        json?.let { gson.fromJson(it, Array<HabitStatementRevision>::class.java)?.toList().orEmpty() }.orEmpty()
    }.getOrDefault(emptyList())
}
