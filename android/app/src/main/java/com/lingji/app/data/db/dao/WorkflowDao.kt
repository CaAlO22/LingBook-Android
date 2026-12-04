package com.lingji.app.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.lingji.app.data.db.entities.AgentWorkflowEntity
import com.lingji.app.data.db.entities.WorkflowNodeEntity

@Dao
interface WorkflowDao {

    @Query("SELECT * FROM agent_workflows ORDER BY updatedAt DESC")
    suspend fun getAllOnce(): List<AgentWorkflowEntity>

    @Query("SELECT * FROM agent_workflows WHERE id = :id")
    suspend fun getByIdOnce(id: String): AgentWorkflowEntity?

    @Query("SELECT * FROM agent_workflows WHERE name = :name COLLATE NOCASE")
    suspend fun getByNameOnce(name: String): AgentWorkflowEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(workflow: AgentWorkflowEntity)

    @Query("UPDATE agent_workflows SET name = :name, description = :description, updatedAt = :updatedAt WHERE id = :id")
    suspend fun update(id: String, name: String, description: String, updatedAt: Long)

    @Query("DELETE FROM agent_workflows WHERE id = :id")
    suspend fun deleteById(id: String)

    // ── 节点 ──

    @Query("SELECT * FROM workflow_nodes WHERE workflowId = :workflowId ORDER BY orderIndex ASC")
    suspend fun getNodesOnce(workflowId: String): List<WorkflowNodeEntity>

    @Query("SELECT * FROM workflow_nodes WHERE id = :id")
    suspend fun getNodeByIdOnce(id: String): WorkflowNodeEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNode(node: WorkflowNodeEntity)

    @Query(
        "UPDATE workflow_nodes SET name = :name, orderIndex = :orderIndex, " +
            "markdown = :markdown, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun updateNode(id: String, name: String, orderIndex: Int, markdown: String, updatedAt: Long)

    @Query("DELETE FROM workflow_nodes WHERE workflowId = :workflowId")
    suspend fun deleteNodesByWorkflow(workflowId: String)

    @Query("DELETE FROM workflow_nodes WHERE id = :id")
    suspend fun deleteNodeById(id: String)
}