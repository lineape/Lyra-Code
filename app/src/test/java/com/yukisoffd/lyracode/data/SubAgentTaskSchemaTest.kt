package com.yukisoffd.lyracode.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentTaskSchemaTest {
    @Test
    fun `the batch table carries every column the resume logic reads`() {
        val ddl = SubAgentTaskSchema.CREATE_TABLE
        listOf(
            "parent_conversation_id",
            "batch_id",
            "task_index",
            "child_conversation_id",
            "previous_child_conversation_id",
            "restart_reason_code",
            "restart_reason",
            "task_text",
            "write_paths",
            "read_only",
            "expected_output",
            "capability_hint",
            "preferred_agent",
            "user_message_id",
            "tool_call_id",
            "status",
            "delivered",
            "created_at",
            "updated_at",
        ).forEach { column ->
            assertTrue("missing column $column", ddl.contains(column))
        }
        assertTrue(ddl.contains("PRIMARY KEY (parent_conversation_id, batch_id, task_index)"))
        assertEquals(15, SubAgentTaskSchema.DATABASE_VERSION)
        assertEquals("ALTER TABLE sub_agent_tasks ADD COLUMN tool_call_id TEXT NOT NULL DEFAULT ''", SubAgentTaskSchema.UPGRADE_13_TO_14)
        assertEquals(3, SubAgentTaskSchema.UPGRADE_14_TO_15.size)
        assertTrue(SubAgentTaskSchema.UPGRADE_14_TO_15.any { it.contains("previous_child_conversation_id") })
        assertTrue(SubAgentTaskSchema.UPGRADE_14_TO_15.any { it.contains("restart_reason_code") })
        assertTrue(SubAgentTaskSchema.UPGRADE_14_TO_15.any { it.contains("restart_reason TEXT") })
        assertTrue(SubAgentTaskSchema.CREATE_INDEX.contains("idx_sub_agent_tasks_open"))
    }
}
