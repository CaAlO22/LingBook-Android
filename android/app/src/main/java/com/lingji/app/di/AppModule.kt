package com.lingji.app.di

import android.content.Context
import androidx.room.Room
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.dao.SubjectSummaryDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): LingjiDatabase {
        return Room.databaseBuilder(
            context.applicationContext,
            LingjiDatabase::class.java,
            "lingji_database"
        )
            .addMigrations(
                LingjiDatabase.MIGRATION_1_2,
                LingjiDatabase.MIGRATION_2_3,
                LingjiDatabase.MIGRATION_3_4,
                LingjiDatabase.MIGRATION_4_5,
                LingjiDatabase.MIGRATION_5_6,
                LingjiDatabase.MIGRATION_6_7,
                LingjiDatabase.MIGRATION_7_8,
                LingjiDatabase.MIGRATION_8_9,
                LingjiDatabase.MIGRATION_9_10,
                LingjiDatabase.MIGRATION_10_11,
                LingjiDatabase.MIGRATION_11_12,
                LingjiDatabase.MIGRATION_12_13,
                LingjiDatabase.MIGRATION_13_14,
                LingjiDatabase.MIGRATION_14_15,
                LingjiDatabase.MIGRATION_15_16,
                LingjiDatabase.MIGRATION_16_17,
                LingjiDatabase.MIGRATION_17_18,
                LingjiDatabase.MIGRATION_18_19,
                LingjiDatabase.MIGRATION_19_20,
                LingjiDatabase.MIGRATION_20_21,
                LingjiDatabase.MIGRATION_21_22,
                LingjiDatabase.MIGRATION_22_23,
                LingjiDatabase.MIGRATION_23_24,
                LingjiDatabase.MIGRATION_24_25,
                LingjiDatabase.MIGRATION_25_26,
                LingjiDatabase.MIGRATION_26_27,
                LingjiDatabase.MIGRATION_27_28,
                LingjiDatabase.MIGRATION_28_29,
                LingjiDatabase.MIGRATION_29_30,
                LingjiDatabase.MIGRATION_30_31,
                LingjiDatabase.MIGRATION_31_32,
                LingjiDatabase.MIGRATION_32_33,
                LingjiDatabase.MIGRATION_33_34,
                LingjiDatabase.MIGRATION_34_35,
                LingjiDatabase.MIGRATION_35_36,
                LingjiDatabase.migration36To37(context),
                LingjiDatabase.MIGRATION_37_38,
                LingjiDatabase.MIGRATION_38_39,
                LingjiDatabase.MIGRATION_39_40
            )
            // 信息岛：这里原先挂了一个 onOpen 回调，把 length(content) > 1200000 的页面整行
            // 置空来规避 CursorWindow 超限。那是静默删用户正文的做法（正文一旦超限，下次开库
            // 就没了）。改由 NotebookContentRepair 在启动时按聊天侧同一套策略处理：先重压内联
            // 图片，压不下去才丢图/截断，写入侧另有 InlineContentBudget 兜底。
            .build()
    }

    @Provides
    fun provideSubjectDao(database: LingjiDatabase) = database.subjectDao()

    @Provides
    fun provideFragmentDao(database: LingjiDatabase) = database.fragmentDao()

    @Provides
    fun provideNotebookPageDao(database: LingjiDatabase) = database.notebookPageDao()

    @Provides
    fun provideSettingsDao(database: LingjiDatabase) = database.settingsDao()

    @Provides
    fun provideSubjectSummaryDao(database: LingjiDatabase) = database.subjectSummaryDao()

    @Provides
    fun provideHomeChatDao(database: LingjiDatabase) = database.homeChatDao()

    @Provides
    fun provideHomeFragmentDao(database: LingjiDatabase) = database.homeFragmentDao()

    @Provides
    fun provideFolderDao(database: LingjiDatabase) = database.folderDao()

    @Provides
    fun provideNoteRevisionDao(database: LingjiDatabase) = database.noteRevisionDao()

    @Provides
    fun provideSyncTombstoneDao(database: LingjiDatabase) = database.syncTombstoneDao()

    @Provides
    fun provideTodoItemDao(database: LingjiDatabase) = database.todoItemDao()

    @Provides
    fun provideModelConfigDao(database: LingjiDatabase) = database.modelConfigDao()

    @Provides
    fun provideAgentMemoryDao(database: LingjiDatabase) = database.agentMemoryDao()

    @Provides
    fun provideAgentNoticeDao(database: LingjiDatabase) = database.agentNoticeDao()

    @Provides
    fun provideWorkflowDao(database: LingjiDatabase) = database.workflowDao()

    @Provides
    fun provideWorkflowRunDao(database: LingjiDatabase) = database.workflowRunDao()

    @Provides
    fun provideWorkflowNotebookDao(database: LingjiDatabase) = database.workflowNotebookDao()

    @Provides
    fun provideMcpServerDao(database: LingjiDatabase) = database.mcpServerDao()

    @Provides
    fun provideDreamStateDao(database: LingjiDatabase) = database.dreamStateDao()

    @Provides
    fun provideSayCandidateDao(database: LingjiDatabase) = database.sayCandidateDao()

    @Provides
    fun provideDiaryDao(database: LingjiDatabase) = database.diaryDao()

    @Provides
    fun provideDiaryRevisionDao(database: LingjiDatabase) = database.diaryRevisionDao()

    @Provides
    fun provideHabitAuditDao(database: LingjiDatabase) = database.habitAuditDao()

    @Provides
    fun provideImpressionDao(database: LingjiDatabase) = database.impressionDao()

    @Provides
    fun provideProfileClueDao(database: LingjiDatabase) = database.profileClueDao()

    @Provides
    fun provideHabitDao(database: LingjiDatabase) = database.habitDao()

    @Provides
    fun provideDreamContentDao(database: LingjiDatabase) = database.dreamContentDao()
}
